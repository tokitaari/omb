#!/usr/bin/env bash
# End-to-end test of the Helm chart in a local kind cluster. See docs/testing/test-catalog.md (T-26 to T-30).
# Prerequisites: docker, kind, kubectl, helm, curl, and the image omb:<version in pom.xml>, built with
#   docker build -t omb:"$(dev/release.sh version)" .   (see Dockerfile).
# Usage: e2e/kind-e2e.sh            (keeps the cluster afterwards for inspection)
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER=omb-e2e
VERSION="$(dev/release.sh version)"
IMAGES=("omb:$VERSION" rabbitmq:4.4.1-management icr.io/ibm-messaging/mq:10.0.1.0-r2 dockurr/samba:4.23.10 postgres:18.7)
PASSED=0

step() { echo; echo "=== $*"; }
pass() { echo "PASS: $*"; PASSED=$((PASSED + 1)); }
fail() { echo "FAIL: $*"; exit 1; }
# Retries a command until it succeeds or the timeout (seconds) is reached.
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
queue_messages() { rabbit_api "http://localhost:15672/api/queues/%2F/$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["messages"])'; }
queue_payloads() {
  rabbit_api -X POST "http://localhost:15672/api/queues/%2F/$1/get" \
    -d '{"count":100,"ackmode":"ack_requeue_true","encoding":"auto"}' \
    | python3 -c 'import json,sys; print("\n".join(m["payload"] for m in json.load(sys.stdin)))'
}
smb() { kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c "$1" 2>/dev/null; }
mq_depth() {
  kubectl exec deploy/ibmmq -- bash -c "echo \"DISPLAY QSTATUS('$1') CURDEPTH\" | runmqsc QM1" \
    | sed -n 's/.*CURDEPTH(\([0-9]*\)).*/\1/p'
}
omb_pod() { kubectl get pod -l app.kubernetes.io/name=omb -o jsonpath='{.items[0].metadata.name}'; }

step "Cluster and images"
kind get clusters | grep -qx "$CLUSTER" || kind create cluster --name "$CLUSTER" --config e2e/kind-cluster.yaml --wait 180s
kubectl config use-context "kind-$CLUSTER" >/dev/null
# Save a single platform first: multi-platform images pulled with the containerd image store
# only hold one platform, which makes "kind load docker-image" fail.
archive=$(mktemp -d)
for image in "${IMAGES[@]}"; do
  docker save --platform linux/amd64 -o "$archive/image.tar" "$image"
  kind load image-archive "$archive/image.tar" --name "$CLUSTER" >/dev/null
done
rm -rf "$archive"

step "Infrastructure"
# Start from a clean state: no bridge, fresh brokers and share (they keep no data across pods).
helm uninstall omb --wait >/dev/null 2>&1 || true
kubectl delete -f e2e/infra.yaml --ignore-not-found --wait >/dev/null
kubectl apply -f e2e/infra.yaml >/dev/null
for d in rabbitmq ibmmq samba postgres; do kubectl rollout status deploy/$d --timeout=600s >/dev/null; done
pkill -f "port-forward svc/rabbitmq" || true
kubectl port-forward svc/rabbitmq 15672:15672 >/dev/null 2>&1 &
eventually 30 rabbit_api http://localhost:15672/api/overview || fail "RabbitMQ management API not reachable"
for q in e2e.out e2e.in; do rabbit_api -X PUT "http://localhost:15672/api/queues/%2F/$q" -d '{"durable":true}' >/dev/null || true; done
smb "mkdir inbox; mkdir outbox" >/dev/null || true

step "Install chart"
kubectl create secret generic omb-credentials --dry-run=client -o yaml \
  --from-literal=RABBITMQ_PASSWORD=omb-secret --from-literal=IBMMQ_PASSWORD=omb-secret \
  --from-literal=OMB_DB_PASSWORD=omb-secret --from-literal=OMB_SMB_NAS_PASSWORD=omb-secret | kubectl apply -f - >/dev/null
helm upgrade --install omb deploy/helm/omb -f e2e/values-e2e.yaml --wait --timeout 5m >/dev/null
kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=omb --timeout=180s >/dev/null
pass "T-26 chart installs, pod becomes ready ($(omb_pod))"

step "T-27 IBM MQ -> RabbitMQ"
kubectl exec deploy/ibmmq -- bash -c 'printf "hello from kubernetes\n" | /opt/mqm/samp/bin/amqsput DEV.QUEUE.1 QM1' >/dev/null
eventually 30 bash -c "[ \"\$(curl -sf -u omb:omb-secret http://localhost:15672/api/queues/%2F/e2e.out | python3 -c 'import json,sys; print(json.load(sys.stdin)[\"messages\"])')\" -ge 1 ]" \
  || fail "message did not reach e2e.out"
queue_payloads e2e.out | grep -qx "HELLO FROM KUBERNETES" || fail "unexpected payload in e2e.out"
pass "T-27 MQ message arrived transformed in RabbitMQ"

step "T-28 RabbitMQ -> SMB and SMB -> IBM MQ"
publish e2e.in "Lieferschein K8S-1" k8s-1
eventually 30 bash -c "kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c 'ls inbox/e2e-k8s-1.txt' 2>/dev/null | grep -q e2e-k8s-1.txt" \
  || fail "file e2e-k8s-1.txt not written"
before=$(mq_depth DEV.QUEUE.2)
kubectl exec deploy/samba -- sh -c 'printf "<auftrag id=\"K8S\"/>" > /tmp/a.xml && smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c "put /tmp/a.xml outbox/auftrag-k8s.xml"' >/dev/null 2>&1
eventually 30 bash -c "[ \"\$(kubectl exec deploy/ibmmq -- bash -c \"echo \\\"DISPLAY QSTATUS('DEV.QUEUE.2') CURDEPTH\\\" | runmqsc QM1\" | sed -n 's/.*CURDEPTH(\\([0-9]*\\)).*/\\1/p')\" -gt $before ]" \
  || fail "file from outbox did not reach DEV.QUEUE.2"
# The file is moved after delivery has completed, so allow a moment.
eventually 15 bash -c "kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c 'ls outbox/.done/auftrag-k8s.xml' 2>/dev/null | grep -q auftrag-k8s.xml" \
  || fail "source file not moved to .done"
pass "T-28 RabbitMQ -> file and file -> MQ delivered, source file moved to .done"

step "T-29 No message lost while the pod restarts"
old_pod=$(omb_pod)
kubectl delete pod "$old_pod" --wait=false >/dev/null
for i in $(seq 1 20); do publish e2e.in "restart message $i" "restart-$i"; done
kubectl wait --for=delete pod/"$old_pod" --timeout=120s >/dev/null
kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=omb --timeout=180s >/dev/null
eventually 60 bash -c "[ \$(kubectl exec deploy/samba -- smbclient //localhost/Shared -U omb%omb-secret -m SMB3 -c 'ls inbox/e2e-restart-*' 2>/dev/null | grep -c 'e2e-restart-') -eq 20 ]" \
  || fail "not all 20 messages written after restart"
# Queue statistics in the management API lag a few seconds behind.
eventually 20 bash -c "[ \"\$(curl -sf -u omb:omb-secret http://localhost:15672/api/queues/%2F/e2e.in | python3 -c 'import json,sys; print(json.load(sys.stdin)[\"messages\"])')\" -eq 0 ]" \
  || fail "messages left in e2e.in"
[ "$(kubectl get pods -l app.kubernetes.io/name=omb --no-headers | wc -l)" -eq 1 ] || fail "more than one bridge pod"
pass "T-29 all 20 messages sent during the restart were delivered by the new pod ($(omb_pod))"

step "T-30 Broker outage: not ready, but not restarted"
pod=$(omb_pod)
pkill -f "port-forward svc/rabbitmq" || true
kubectl scale deploy/rabbitmq --replicas=0 >/dev/null
kubectl wait --for=condition=ready=false pod/"$pod" --timeout=120s >/dev/null || fail "pod stayed ready without RabbitMQ"
sleep 40
[ "$(kubectl get pod "$pod" -o jsonpath='{.status.containerStatuses[0].restartCount}')" -eq 0 ] || fail "pod was restarted during the outage"
kubectl scale deploy/rabbitmq --replicas=1 >/dev/null
kubectl wait --for=condition=ready pod/"$pod" --timeout=240s >/dev/null || fail "pod did not become ready again"
pass "T-30 pod went not-ready during the RabbitMQ outage, was not restarted, and recovered"
kubectl port-forward svc/rabbitmq 15672:15672 >/dev/null 2>&1 &

echo
echo "All $PASSED end-to-end checks passed."
