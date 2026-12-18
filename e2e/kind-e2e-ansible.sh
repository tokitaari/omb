#!/usr/bin/env bash
# End-to-end test of the Ansible role tokitaari.omb.omb_kubernetes in a local kind cluster. It also
# tests the publication of the Helm chart as an OCI artifact. See docs/testing/test-catalog.md (T-193 to T-198).
#
# A local registry (registry:3) replaces ghcr.io. The script packages the chart and pushes it there
# with dev/publish-chart.sh, as the release workflow does. The role installs it from there.
# RabbitMQ and PostgreSQL run in the namespace omb-infra, the bridge in omb-ansible.
# Prerequisites: docker, kind, kubectl, helm, curl, and ansible-playbook with the collection
# kubernetes.core and the Python package kubernetes (pip install ansible kubernetes). The images
# omb:<version in pom.xml>, rabbitmq:4.4.1-management, postgres:18.7 and registry:3.
# Usage: e2e/kind-e2e-ansible.sh        (keeps the cluster and the registry after the run)
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER=omb-e2e
VERSION="$(dev/release.sh version)"
NS=omb-ansible
INFRA=omb-infra
REGISTRY=omb-registry
PASSED=0
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"; pkill -f "port-forward -n $INFRA svc/rabbitmq" || true' EXIT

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
rabbit() { curl -sf -u omb:omb-secret -H 'content-type: application/json' "$@"; }
queue_messages() { rabbit "http://localhost:15672/api/queues/%2F/$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["messages"])'; }
pod() { kubectl -n "$NS" get pod -l app.kubernetes.io/name=omb --field-selector=status.phase=Running -o jsonpath='{.items[*].metadata.name}'; }
playbook() {
  ANSIBLE_COLLECTIONS_PATH="$WORK/collections:${ANSIBLE_COLLECTIONS_PATH:-}" ANSIBLE_NOCOLOR=1 \
    ansible-playbook -i localhost, -e @"$WORK/vars.yml" deploy/ansible/playbooks/kubernetes.yml "$@"
}

step "Cluster, images and registry"
kind get clusters | grep -qx "$CLUSTER" || kind create cluster --name "$CLUSTER" --config e2e/kind-cluster.yaml --wait 180s
kubectl config use-context "kind-$CLUSTER" >/dev/null
archive=$(mktemp -d)
for image in "omb:$VERSION" rabbitmq:4.4.1-management postgres:18.7; do
  docker save --platform linux/amd64 -o "$archive/image.tar" "$image"
  kind load image-archive "$archive/image.tar" --name "$CLUSTER" >/dev/null
done
rm -rf "$archive"
docker rm -f "$REGISTRY" >/dev/null 2>&1 || true
docker run -d --name "$REGISTRY" -p 127.0.0.1:5001:5000 registry:3 >/dev/null
eventually 30 curl -sf http://127.0.0.1:5001/v2/ || fail "registry did not start"

step "Infrastructure: RabbitMQ and PostgreSQL in $INFRA"
kubectl delete namespace "$NS" --ignore-not-found --wait >/dev/null
kubectl delete namespace "$INFRA" --ignore-not-found --wait >/dev/null
kubectl create namespace "$INFRA" >/dev/null
python3 - e2e/infra.yaml > "$WORK/infra.yaml" <<'EOF'
import sys, yaml
docs = [d for d in yaml.safe_load_all(open(sys.argv[1])) if d and d["metadata"]["name"] in ("rabbitmq", "postgres")]
print(yaml.safe_dump_all(docs))
EOF
kubectl -n "$INFRA" apply -f "$WORK/infra.yaml" >/dev/null
for d in rabbitmq postgres; do kubectl -n "$INFRA" rollout status deploy/$d --timeout=300s >/dev/null; done
kubectl port-forward -n "$INFRA" svc/rabbitmq 15672:15672 >/dev/null 2>&1 &
eventually 60 rabbit http://localhost:15672/api/overview || fail "RabbitMQ management API not reachable"
for q in k8s.in k8s.out; do rabbit -X PUT "http://localhost:15672/api/queues/%2F/$q" -d '{"durable":true}' >/dev/null; done

step "T-193 The chart is published as an OCI artifact and the role installs it"
mkdir -p "$WORK/dist" "$WORK/collections/ansible_collections/tokitaari"
ln -s "$PWD/deploy/ansible" "$WORK/collections/ansible_collections/tokitaari/omb"
helm package deploy/helm/omb --destination "$WORK/dist" >/dev/null
ref=$(dev/publish-chart.sh "$WORK/dist/omb-$VERSION.tgz" oci://localhost:5001/charts --plain-http 2>/dev/null)
[[ "$ref" == localhost:5001/charts/omb@sha256:* ]] || fail "unexpected reference from dev/publish-chart.sh: $ref"
cat > "$WORK/vars.yml" <<EOF
omb_chart: oci://localhost:5001/charts/omb
omb_chart_plain_http: true
omb_kubernetes_namespace: $NS
omb_kubernetes_wait_timeout: 3m
omb_database_url: jdbc:postgresql://postgres.$INFRA:5432/omb
omb_database_password: omb-secret
omb_secrets:
  RABBITMQ_PASSWORD: omb-secret
omb_config: |
  omb:
    routes:
      - id: k8s-route
        source: {type: rabbitmq, queue: k8s.in}
        target: {type: rabbitmq, queue: k8s.out}
        transform: "\$simple{body.toUpperCase()}"
omb_helm_values:
  image: {repository: omb, pullPolicy: Never}
  rabbitmq: {host: rabbitmq.$INFRA}
  ibmmq: {enabled: false}
EOF
playbook > "$WORK/run1.log" || { tail -40 "$WORK/run1.log"; fail "first playbook run failed"; }
kubectl -n "$NS" wait --for=condition=ready pod -l app.kubernetes.io/name=omb --timeout=180s >/dev/null || fail "pod not ready"
[ "$(helm -n "$NS" list -o json | python3 -c 'import json,sys; r=json.load(sys.stdin)[0]; print(r["chart"], r["status"])')" = "omb-$VERSION deployed" ] \
  || fail "release not deployed from chart omb-$VERSION"
keys=$(kubectl -n "$NS" get secret omb-credentials -o json | python3 -c 'import json,sys; print(" ".join(sorted(json.load(sys.stdin)["data"])))')
[ "$keys" = "OMB_DB_PASSWORD RABBITMQ_PASSWORD" ] || fail "unexpected keys in omb-credentials: $keys"
helm -n "$NS" get values omb -a | grep -q omb-secret && fail "a password is in the Helm values"
pass "T-193 chart pushed as $ref, release omb-$VERSION deployed and ready, passwords only in Secret omb-credentials"

step "T-194 A second run changes nothing"
playbook > "$WORK/run2.log" || { tail -40 "$WORK/run2.log"; fail "second playbook run failed"; }
grep -Eq "localhost +: ok=[0-9]+ +changed=0 " "$WORK/run2.log" || { grep -A3 "PLAY RECAP" "$WORK/run2.log"; fail "second run changed something"; }
[ "$(helm -n "$NS" history omb -o json | python3 -c 'import json,sys; print(len(json.load(sys.stdin)))')" = 1 ] || fail "second run made a new revision"
pass "T-194 second run: changed=0, still revision 1"

step "T-195 Messages flow through the bridge"
rabbit -X POST "http://localhost:15672/api/exchanges/%2F/amq.default/publish" \
  -d '{"properties":{"delivery_mode":2,"message_id":"k8s-1","content_type":"text/plain"},"routing_key":"k8s.in","payload":"hello from ansible","payload_encoding":"string"}' >/dev/null
eventually 60 bash -c '[ "$(curl -sf -u omb:omb-secret http://localhost:15672/api/queues/%2F/k8s.out | python3 -c "import json,sys; print(json.load(sys.stdin)[\"messages\"])")" -ge 1 ]' \
  || fail "message did not reach k8s.out"
payload=$(rabbit -X POST "http://localhost:15672/api/queues/%2F/k8s.out/get" -d '{"count":1,"ackmode":"ack_requeue_true","encoding":"auto"}' \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["payload"])')
[ "$payload" = "HELLO FROM ANSIBLE" ] || fail "unexpected payload $payload"
pass "T-195 k8s.in -> k8s.out upper-cased"

step "T-196 A new credential rolls the pod"
before=$(pod)
python3 - "$WORK/vars.yml" <<'EOF'
import sys, yaml
p = sys.argv[1]; v = yaml.safe_load(open(p)); v["omb_secrets"]["OMB_TEST_TOKEN"] = "token-1"; yaml.safe_dump(v, open(p, "w"))
EOF
playbook > "$WORK/run3.log" || { tail -40 "$WORK/run3.log"; fail "playbook run with a new credential failed"; }
eventually 120 bash -c "[ -n \"\$(kubectl -n $NS get pod -l app.kubernetes.io/name=omb -o jsonpath='{.items[?(@.status.containerStatuses[0].ready==true)].metadata.name}')\" ] && [ \"\$(kubectl -n $NS get pod -l app.kubernetes.io/name=omb -o jsonpath='{.items[*].metadata.name}')\" != '$before' ]" \
  || fail "pod not replaced"
after=$(pod)
kubectl -n "$NS" get deploy omb -o json | python3 -c '
import json, sys
env = json.load(sys.stdin)["spec"]["template"]["spec"]["containers"][0]["env"]
ref = [e["valueFrom"]["secretKeyRef"] for e in env if e["name"] == "OMB_TEST_TOKEN"]
assert ref == [{"key": "OMB_TEST_TOKEN", "name": "omb-credentials"}], ref
' || fail "OMB_TEST_TOKEN not passed from the Secret"
pass "T-196 pod $before replaced by $after, OMB_TEST_TOKEN from Secret omb-credentials"

step "T-197 A release that does not get ready is rolled back"
revision=$(helm -n "$NS" history omb -o json | python3 -c 'import json,sys; print(json.load(sys.stdin)[-1]["revision"])')
if playbook -e '{"omb_helm_values": {"image": {"repository": "omb", "pullPolicy": "Never", "tag": "does-not-exist"}, "rabbitmq": {"host": "rabbitmq.'"$INFRA"'"}, "ibmmq": {"enabled": false}}}' \
     -e omb_kubernetes_wait_timeout=90s > "$WORK/run4.log" 2>&1; then
  fail "the playbook succeeded with an image that does not exist"
fi
status=$(helm -n "$NS" history omb -o json | python3 -c 'import json,sys; h=json.load(sys.stdin); print(h[-1]["status"], h[-1]["description"])')
[[ "$status" == deployed\ Rollback\ to\ $revision* ]] || fail "not rolled back: $status"
kubectl -n "$NS" get deploy omb -o jsonpath='{.spec.template.spec.containers[0].image}' | grep -qx "omb:$VERSION" || fail "image not restored"
kubectl -n "$NS" rollout status deploy/omb --timeout=120s >/dev/null || fail "bridge not ready after the rollback"
pass "T-197 playbook failed, release rolled back to revision $revision ($status), bridge ready on omb:$VERSION"

step "T-198 omb_kubernetes_state absent uninstalls"
playbook -e omb_kubernetes_state=absent > "$WORK/run5.log" || { tail -40 "$WORK/run5.log"; fail "uninstall failed"; }
[ -z "$(helm -n "$NS" list -q)" ] || fail "release still installed"
kubectl -n "$NS" get secret omb-credentials >/dev/null 2>&1 && fail "Secret omb-credentials still there"
kubectl get namespace "$NS" >/dev/null || fail "namespace removed"
pass "T-198 release and Secret removed, namespace $NS kept"

echo
echo "All $PASSED end-to-end checks passed."
