#!/usr/bin/env bash
# End-to-end test of the built-in PostgreSQL (postgresql.enabled, CloudNativePG) in a local kind cluster.
# See docs/testing/test-catalog.md (T-171 to T-175).
# Prerequisites: as e2e/kind-e2e.sh (including the image omb:<version in pom.xml>), plus the CloudNativePG operator chart and images.
# Usage: e2e/kind-e2e-postgresql.sh            (keeps the cluster afterwards for inspection)
# Environment:
#   CNPG_CHART     operator chart: a local chart directory or "cloudnative-pg" from the CloudNativePG
#                  chart repository (default; needs https://cloudnative-pg.github.io/charts)
#   CNPG_VERSION   chart version when CNPG_CHART is the repository chart (default 0.30.0, operator 1.31.0)
#   PG_IMAGE       PostgreSQL image of the database cluster; empty for the operator's default.
#                  Images listed in LOAD_IMAGES are loaded into kind from the local Docker daemon.
#   LOAD_IMAGES    extra local images to load, separated by spaces (for example a locally built operator)
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER=omb-e2e
CNPG_CHART=${CNPG_CHART:-cloudnative-pg}
CNPG_VERSION=${CNPG_VERSION:-0.30.0}
PG_IMAGE=${PG_IMAGE:-}
VERSION="$(dev/release.sh version)"
IMAGES=("omb:$VERSION" rabbitmq:4.4.1-management icr.io/ibm-messaging/mq:10.0.1.0-r2 dockurr/samba:4.23.10)
read -r -a EXTRA <<< "${LOAD_IMAGES:-}"
PASSED=0

step() { echo; echo "=== $*"; }
pass() { echo "PASS: $*"; PASSED=$((PASSED + 1)); }
fail() { echo "FAIL: $*"; exit 1; }
eventually() {
  local timeout=$1; shift
  local end=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -ge $end ] && return 1
    sleep 2
  done
}

rabbit_api() { curl -sf -u omb:omb-secret -H 'content-type: application/json' "$@"; }
publish() { # queue body message_id
  rabbit_api -X POST "http://localhost:15672/api/exchanges/%2F/amq.default/publish" \
    -d "{\"properties\":{\"delivery_mode\":2,\"message_id\":\"$3\"},\"routing_key\":\"$1\",\"payload\":\"$2\",\"payload_encoding\":\"string\"}" >/dev/null
}
inbox_count() { # file name pattern; counts listing lines only (an error line also names the file)
  kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c "ls inbox/$1" 2>/dev/null \
    | grep -cE "^  ${1//\*/.*} +[A-Z]* +[0-9]" || true
}
export -f inbox_count
primary() { kubectl get pod -l cnpg.io/cluster=omb-db,cnpg.io/instanceRole=primary -o jsonpath='{.items[0].metadata.name}'; }
sql() { kubectl exec "$(primary)" -c postgres -- psql -U postgres -d omb -tAc "$1"; }
omb_pod() { kubectl get pod -l app.kubernetes.io/name=omb -o jsonpath='{.items[0].metadata.name}'; }
cluster_ready() { [ "$(kubectl get cluster omb-db -o jsonpath='{.status.readyInstances}')" = "$1" ]; }
install_omb() { # extra helm arguments
  local args=(-f e2e/values-e2e.yaml --set postgresql.enabled=true)
  [ -n "$PG_IMAGE" ] && args+=(--set "postgresql.imageName=$PG_IMAGE")
  helm upgrade --install omb deploy/helm/omb "${args[@]}" "$@" --wait --timeout 8m >/dev/null
}

step "Cluster, images and CloudNativePG operator"
kind get clusters | grep -qx "$CLUSTER" || kind create cluster --name "$CLUSTER" --config e2e/kind-cluster.yaml --wait 180s
kubectl config use-context "kind-$CLUSTER" >/dev/null
archive=$(mktemp -d)
for image in "${IMAGES[@]}" ${PG_IMAGE:+"$PG_IMAGE"} "${EXTRA[@]}"; do
  docker image inspect "$image" >/dev/null 2>&1 || continue
  docker save --platform linux/amd64 -o "$archive/image.tar" "$image"
  kind load image-archive "$archive/image.tar" --name "$CLUSTER" >/dev/null
done
rm -rf "$archive"
if [ -d "$CNPG_CHART" ]; then
  helm upgrade --install cnpg "$CNPG_CHART" -n cnpg-system --create-namespace --wait >/dev/null
else
  helm upgrade --install cnpg "$CNPG_CHART" --repo https://cloudnative-pg.github.io/charts --version "$CNPG_VERSION" \
    -n cnpg-system --create-namespace --wait >/dev/null
fi

step "Infrastructure"
helm uninstall omb --wait >/dev/null 2>&1 || true
kubectl delete cluster omb-db --ignore-not-found --wait >/dev/null
kubectl delete -f e2e/infra.yaml --ignore-not-found --wait >/dev/null
kubectl apply -f e2e/infra.yaml >/dev/null
# The external database of infra.yaml is not used here.
kubectl scale deploy/postgres --replicas=0 >/dev/null
for d in rabbitmq ibmmq samba; do kubectl rollout status deploy/$d --timeout=600s >/dev/null; done
pkill -f "port-forward svc/rabbitmq" || true
kubectl port-forward svc/rabbitmq 15672:15672 >/dev/null 2>&1 &
eventually 30 rabbit_api http://localhost:15672/api/overview || fail "RabbitMQ management API not reachable"
rabbit_api -X PUT "http://localhost:15672/api/queues/%2F/e2e.in" -d '{"durable":true}' >/dev/null || true
rabbit_api -X PUT "http://localhost:15672/api/queues/%2F/e2e.out" -d '{"durable":true}' >/dev/null || true
kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c "mkdir inbox; mkdir outbox" >/dev/null 2>&1 || true
# The Secret has no database password: it comes from the Secret CloudNativePG generates.
kubectl create secret generic omb-credentials --dry-run=client -o yaml \
  --from-literal=RABBITMQ_PASSWORD=omb-secret --from-literal=IBMMQ_PASSWORD=omb-secret \
  --from-literal=OMB_SMB_NAS_PASSWORD=omb-secret | kubectl apply -f - >/dev/null

step "T-171 Chart creates the database and the bridge connects with verified TLS"
install_omb
cluster_ready 1 || fail "database cluster not ready"
kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=omb --timeout=180s >/dev/null
[ "$(sql "select count(*) from pg_stat_ssl s join pg_stat_activity a using (pid) where a.usename = 'omb' and not s.ssl")" = 0 ] \
  || fail "bridge has a connection without TLS"
[ "$(sql "select count(*) from pg_stat_ssl s join pg_stat_activity a using (pid) where a.usename = 'omb' and s.ssl")" -ge 1 ] \
  || fail "bridge has no TLS connection to the database"
kubectl get secret omb-credentials -o jsonpath='{.data}' | grep -q OMB_DB_PASSWORD && fail "unexpected OMB_DB_PASSWORD"
pass "T-171 Cluster omb-db ready, bridge pod $(omb_pod) ready, all its database connections use TLS"

step "T-172 Messages flow and duplicates are filtered with the built-in database"
publish e2e.in "built-in database" pg-1
eventually 60 bash -c '[ "$(inbox_count e2e-pg-1.txt)" -eq 1 ]' \
  || fail "file e2e-pg-1.txt not written"
kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c "del inbox/e2e-pg-1.txt" >/dev/null 2>&1
publish e2e.in "built-in database again" pg-1
eventually 30 bash -c "[ \"\$(curl -sf -u omb:omb-secret http://localhost:15672/api/queues/%2F/e2e.in | python3 -c 'import json,sys; print(json.load(sys.stdin)[\"messages\"])')\" -eq 0 ]" \
  || fail "duplicate not consumed"
sleep 5
[ "$(inbox_count 'e2e-pg-1.txt')" -eq 0 ] || fail "duplicate pg-1 was written again"
[ "$(sql "select count(*) from camel_messageprocessed where messageid like '%pg-1%'")" -ge 1 ] || fail "message id not stored"
pass "T-172 message delivered, its id stored in omb-db, the duplicate was dropped"

step "T-173 helm uninstall keeps the database; a new install uses the same data"
before=$(sql "select count(*) from camel_messageprocessed")
helm uninstall omb --wait >/dev/null
sleep 5
kubectl get cluster omb-db >/dev/null 2>&1 || fail "Cluster omb-db was deleted with the release"
cluster_ready 1 || fail "database not ready after uninstall"
install_omb
kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=omb --timeout=180s >/dev/null
[ "$(sql "select count(*) from camel_messageprocessed")" -ge "$before" ] || fail "processed ids lost"
publish e2e.in "after reinstall" pg-1
sleep 10
[ "$(inbox_count 'e2e-pg-1.txt')" -eq 0 ] || fail "pg-1 was not recognised as duplicate after reinstall"
pass "T-173 Cluster kept on uninstall; after reinstall pg-1 is still known as a duplicate"

step "T-174 Failover: no message lost when the primary fails"
install_omb --set postgresql.instances=3
eventually 600 cluster_ready 3 || fail "three instances not ready"
eventually 120 bash -c "[ \$(kubectl exec \$(kubectl get pod -l cnpg.io/cluster=omb-db,cnpg.io/instanceRole=primary -o jsonpath='{.items[0].metadata.name}') -c postgres -- psql -U postgres -tAc \"select count(*) from pg_stat_replication where sync_state in ('quorum', 'sync')\") -ge 1 ]" \
  || fail "no synchronous standby"
old=$(primary)
kubectl delete pod "$old" --wait=false >/dev/null
for i in $(seq 1 20); do publish e2e.in "failover message $i" "failover-$i"; done
eventually 180 bash -c "p=\$(kubectl get pod -l cnpg.io/cluster=omb-db,cnpg.io/instanceRole=primary -o jsonpath='{.items[0].metadata.name}'); [ -n \"\$p\" ] && [ \"\$p\" != $old ]" \
  || fail "no new primary"
eventually 180 bash -c '[ "$(inbox_count "e2e-failover-*")" -eq 20 ]' \
  || fail "not all 20 messages written after failover"
eventually 60 bash -c "[ \"\$(curl -sf -u omb:omb-secret http://localhost:15672/api/queues/%2F/e2e.in | python3 -c 'import json,sys; print(json.load(sys.stdin)[\"messages\"])')\" -eq 0 ]" \
  || fail "messages left in e2e.in"
kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=omb --timeout=180s >/dev/null || fail "bridge not ready after failover"
pass "T-174 synchronous standby in place; primary $old replaced by $(primary); all 20 messages sent during the failover delivered"

step "T-175 The database resources match the installed CloudNativePG schema"
helm template omb deploy/helm/omb -f e2e/values-e2e.yaml --set postgresql.enabled=true --set postgresql.instances=3 \
  --set postgresql.podMonitor.enabled=false --api-versions postgresql.cnpg.io/v1/Cluster \
  | kubectl apply --dry-run=server -f - >/dev/null 2>/tmp/omb-dry-run.log || { cat /tmp/omb-dry-run.log; fail "server-side validation failed"; }
pass "T-175 rendered chart accepted by the API server (server-side dry run)"

echo
echo "All $PASSED end-to-end checks passed."
