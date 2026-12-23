#!/usr/bin/env bash
# End-to-end test of omb-install --kubernetes (deploy/installer) in a local kind cluster. See
# docs/testing/test-catalog.md (T-311 to T-314, T-327 and T-330).
#
# A local registry has the image of this branch and two later versions of it: 99.1.0 adds a table,
# and a migration of 99.2.0 fails. RabbitMQ and PostgreSQL run in the namespace omb-infra. The bridge
# runs in the namespaces omb-a (external database) and omb-b (CloudNativePG).
# Prerequisites:
# - docker, kind, kubectl, helm 3.8 or later, skopeo, curl, python3 and script (util-linux).
# - The archive of dev/build-installer.py in the folder ARCHIVES.
# - The images rabbitmq:4.4.1-management, postgres:18.7, registry:3 and those of CNPG_MANIFEST.
# - The image omb with the version in pom.xml.
# Environment:
#   CNPG_MANIFEST  file with the CloudNativePG operator (its image and PG_IMAGE are loaded into kind)
#   PG_IMAGE       PostgreSQL image of the operator (default: its default image)
#   NODE_IMAGE     image of the kind node (default: the default of kind)
# Usage: e2e/installer-kubernetes-e2e.sh        (keeps the cluster and the registry after the run)
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER=omb-installer
VERSION="$(dev/release.sh version)"
REGISTRY=omb-installer-registry
PORT=5002
CNPG_MANIFEST=${CNPG_MANIFEST:?set it to the manifest of the CloudNativePG operator}
PG_IMAGE=${PG_IMAGE:-ghcr.io/cloudnative-pg/postgresql:19.0-system-trixie}
INFRA=omb-infra
ADMIN_PASSWORD="admin {{ x }} \$1 %h"
PASSED=0
WORK=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null || true; rm -rf "$WORK"' EXIT

step() { echo; echo "=== $*"; }
pass() { echo "PASS: $*"; PASSED=$((PASSED + 1)); }
fail() { echo "FAIL: $*"; exit 1; }
eventually() {
  local end=$((SECONDS + $1)); shift
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -ge $end ] && return 1
    sleep 1
  done
}
rabbit() { curl -sf --noproxy '*' -u omb:omb-secret -H 'content-type: application/json' "$@"; }
queue_has() { [ "$(rabbit "http://localhost:15673/api/queues/%2F/$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["messages"])')" -ge "$2" ]; }
api() { curl -s --noproxy '*' -u "ops:$ADMIN_PASSWORD" "$@"; }

# later_version <version> <migration file>...: an image and an unpacked archive of a later version.
later_version() {
  local version=$1; shift
  mkdir -p "$WORK/$version"
  cp "$@" "$WORK/$version/"
  printf 'FROM omb:%s\nCOPY *.sql /app/BOOT-INF/classes/db/migration/\n' "$VERSION" > "$WORK/$version/Dockerfile"
  docker build -q -t "localhost:$PORT/omb:$version" "$WORK/$version" >/dev/null
  archive "$version"
}
# archive <version>: pushes the image and unpacks an archive with its digest.
archive() {
  docker push -q "localhost:$PORT/omb:$1" >/dev/null
  mkdir "$WORK/omb-installer-$1"
  tar -xzf "$ARCHIVES/omb-installer-$VERSION.tar.gz" -C "$WORK/omb-installer-$1" --strip-components=1
  python3 - "$WORK/omb-installer-$1/release.json" "$1" \
    "$(skopeo inspect --tls-verify=false --format '{{.Digest}}' "docker://localhost:$PORT/omb:$1")" <<'EOF'
import json, sys
path, version, digest = sys.argv[1:]
data = json.load(open(path))
data["version"] = version
data["images"]["bridge"].update(tag=version, digest=digest)
json.dump(data, open(path, "w"))
EOF
}
# installer <version> <namespace> <command> [options]
installer() {
  local version=$1 namespace=$2 command=$3; shift 3
  (cd "$WORK" && "$WORK/omb-installer-$version/omb-install" "$command" --kubernetes --context "kind-$CLUSTER" --namespace "$namespace" "$@")
}
k() { kubectl --context "kind-$CLUSTER" "$@"; }
bridge_image() { k -n "$1" get deployment omb -o jsonpath='{.spec.template.spec.containers[0].image}'; }

# answers <file> <database section>
answers() {
  cat > "$WORK/$1" <<EOF
[database]
$2
[rabbitmq]
enabled = yes
host = rabbitmq.$INFRA
password-file = rabbit
[web]
admin-user = ops
admin-password-file = admin
[images]
bridge = localhost:$PORT/omb
EOF
}
# connect <namespace>: the web UI of the bridge on BASE. A new pod needs a new connection.
connect() {
  [ -z "${FORWARD:-}" ] || kill "$FORWARD" 2>/dev/null || true
  k -n "$1" port-forward service/omb 18080:8080 >/dev/null 2>&1 & FORWARD=$!
  BASE=http://localhost:18080
  eventually 60 curl -sf --noproxy '*' -o /dev/null "$BASE/login" || fail "the web UI does not answer"
}
route() {
  connect "$1"
  [ "$(api -o /dev/null -w '%{http_code}' "$BASE/api/config/mode")" = 200 ] || fail "the administrator cannot log in"
  for q in "$1.in" "$1.out"; do rabbit -X PUT "http://localhost:15673/api/queues/%2F/$q" -d '{"durable":true}'; done
  api -f -X PUT -H 'content-type: application/yaml' "$BASE/api/config?comment=e2e" --data-binary @- >/dev/null <<EOF || fail "the route was refused"
omb:
  routes:
    - id: $1
      source: {type: rabbitmq, queue: $1.in}
      target: {type: rabbitmq, queue: $1.out}
EOF
}
# message <namespace> <n>: message number n goes through the route.
message() {
  rabbit -X POST "http://localhost:15673/api/exchanges/%2F/amq.default/publish" \
    -d "{\"properties\":{\"delivery_mode\":2,\"message_id\":\"$1-$2\"},\"routing_key\":\"$1.in\",\"payload\":\"hello\",\"payload_encoding\":\"string\"}" >/dev/null
  eventually 60 queue_has "$1.out" "$2" || fail "message $2 did not arrive"
}

step "Cluster, registry, RabbitMQ, PostgreSQL and CloudNativePG ($(helm version --short))"
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" \
  || kind create cluster --name "$CLUSTER" ${NODE_IMAGE:+--image "$NODE_IMAGE"} --config e2e/kind-cluster.yaml --wait 180s
docker rm -f "$REGISTRY" >/dev/null 2>&1 || true
docker run -d --name "$REGISTRY" --network kind -p "127.0.0.1:$PORT:5000" registry:3 >/dev/null
docker exec -i "$CLUSTER-control-plane" sh -c "mkdir -p /etc/containerd/certs.d/localhost:$PORT && cat > /etc/containerd/certs.d/localhost:$PORT/hosts.toml" <<EOF
[host."http://$REGISTRY:5000"]
EOF
CNPG_IMAGE=$(sed -n 's/^ *image: *\([^ ]*\/[^ ]*:[^ ]*\)$/\1/p' "$CNPG_MANIFEST" | head -1)
for image in rabbitmq:4.4.1-management postgres:18.7 "$CNPG_IMAGE" "$PG_IMAGE"; do
  docker exec "$CLUSTER-control-plane" crictl inspecti "$image" >/dev/null 2>&1 && continue
  docker save --platform linux/amd64 -o "$WORK/image.tar" "$image"
  kind load image-archive "$WORK/image.tar" --name "$CLUSTER" >/dev/null
  rm "$WORK/image.tar"
done
k delete namespace omb-a omb-b "$INFRA" --ignore-not-found --wait >/dev/null
k create namespace "$INFRA" >/dev/null
python3 - e2e/infra.yaml > "$WORK/infra.yaml" <<'EOF'
import sys
print("---\n".join(d for d in open(sys.argv[1]).read().split("---\n") if "name: rabbitmq" in d or "name: postgres" in d))
EOF
k -n "$INFRA" apply -f "$WORK/infra.yaml" >/dev/null
# The images are already in the node.
sed 's/imagePullPolicy: Always/imagePullPolicy: IfNotPresent/' "$CNPG_MANIFEST" | k apply --server-side --force-conflicts -f - >/dev/null
k -n cnpg-system rollout status deployment/cnpg-controller-manager --timeout=300s >/dev/null
for d in rabbitmq postgres; do k -n "$INFRA" rollout status "deploy/$d" --timeout=300s >/dev/null; done
k -n "$INFRA" port-forward svc/rabbitmq 15673:15672 >/dev/null 2>&1 &
eventually 60 rabbit http://localhost:15673/api/overview || fail "RabbitMQ did not start"
docker tag "omb:$VERSION" "localhost:$PORT/omb:$VERSION"
archive "$VERSION"
echo 'CREATE TABLE E2E_NEW (ID INT);' > "$WORK/V9001__e2e.sql"
echo 'THIS IS NOT SQL;' > "$WORK/V9002__e2e.sql"
later_version 99.1.0 "$WORK/V9001__e2e.sql"
later_version 99.2.0 "$WORK/V9001__e2e.sql" "$WORK/V9002__e2e.sql"
echo omb-secret > "$WORK/rabbit"
echo omb-secret > "$WORK/database"
printf '%s\n' "$ADMIN_PASSWORD" > "$WORK/admin"
answers external.ini "type = external
url = jdbc:postgresql://postgres.$INFRA:5432/omb
password-file = database"
answers cnpg.ini "type = cloudnativepg"

step "T-311 Install with an external database, and change nothing in a second run"
installer "$VERSION" omb-a check --answers "$WORK/external.ini" || fail "check failed"
if k get namespace omb-a >/dev/null 2>&1; then fail "check made the namespace"; fi
installer "$VERSION" omb-a install --answers "$WORK/external.ini" --yes || fail "the installation failed"
route omb-a
message omb-a 1
if { helm --kube-context "kind-$CLUSTER" -n omb-a get values omb -a; k -n omb-a get configmaps -o yaml; } | grep -qF -e omb-secret -e "$ADMIN_PASSWORD"; then
  fail "a password is in the Helm values or in a ConfigMap"
fi
pod=$(k -n omb-a get pod -l app.kubernetes.io/name=omb -o name)
installer "$VERSION" omb-a install --answers "$WORK/external.ini" --yes >/dev/null || fail "the second run failed"
[ "$(k -n omb-a get pod -l app.kubernetes.io/name=omb -o name)" = "$pod" ] || fail "the second run restarted the bridge"
installer "$VERSION" omb-a status || fail "the status is not good"
pass "T-311 administrator, route and status, and no password outside the Secret; a second run does not restart the bridge"

step "T-327 The branding of the web UI, and the way back after a wrong setting"
cp -r "$WORK/omb-installer-$VERSION/branding-example" "$WORK/brand"
printf '[branding]\nfolder = brand\n' >> "$WORK/external.ini"
branded() {
  connect omb-a
  curl -sf --noproxy '*' "$BASE/login" | grep -q "ACME Message Hub" || fail "the login page does not have the title of the branding"
  curl -sf --noproxy '*' "$BASE/branding/assets/logo.svg" | cmp - dev/branding-example/logo.svg || fail "the logo is different"
}
installer "$VERSION" omb-a install --answers "$WORK/external.ini" --yes || fail "the installation failed"
branded
sed -i 's/primary: "#c8102e"/primary: red/' "$WORK/brand/branding.yml"
if installer "$VERSION" omb-a install --answers "$WORK/external.ini" --yes --wait-minutes 1 > "$WORK/color.log" 2>&1; then fail "a wrong color is accepted"; fi
tail -30 "$WORK/color.log"
grep -q "omb.branding.colors.primary" "$WORK/color.log" || fail "the output does not name the wrong setting"
grep -q "Version $VERSION runs again with its settings" "$WORK/color.log" || fail "the old settings are not back"
branded
sed -i 's/primary: red/primary: "#c8102e"/' "$WORK/brand/branding.yml"
pass "T-327 title and logo from the ConfigMap, and the old branding runs again after a wrong color"

step "T-330 Two fonts of 1 MiB each"
for font in regular bold; do { printf wOF2; head -c 1048572 /dev/urandom; } > "$WORK/brand/$font.woff2"; done
cp "$WORK/brand/branding.yml" "$WORK/branding.yml"
printf '    font:\n      family: Large\n      regular: regular.woff2\n      bold: bold.woff2\n' >> "$WORK/brand/branding.yml"
installer "$VERSION" omb-a install --answers "$WORK/external.ini" --yes || fail "the installation failed"
branded
for font in regular bold; do
  curl -sf --noproxy '*' "$BASE/branding/assets/$font.woff2" | cmp - "$WORK/brand/$font.woff2" || fail "the font $font is different"
done
maps() { k -n omb-a get configmaps -l app.kubernetes.io/component=branding -o name | wc -l; }
large=$(maps)
cp "$WORK/branding.yml" "$WORK/brand/branding.yml"
installer "$VERSION" omb-a install --answers "$WORK/external.ini" --yes || fail "the installation failed"
branded
[ "$(maps)" = $((large - 2)) ] || fail "the ConfigMaps of the fonts stay"
pass "T-330 the web UI gives both fonts, and their ConfigMaps go away with the fonts"

step "T-312 A failed update goes back, and the next update works"
connect omb-a
old=$(bridge_image omb-a)
if installer 99.2.0 omb-a update --yes --wait-minutes 2 > "$WORK/failed.log" 2>&1; then fail "the update did not fail"; fi
cat "$WORK/failed.log"
grep -q "ERROR: the change failed.*Version $VERSION runs again" "$WORK/failed.log" || fail "no clear error"
grep -q 'syntax error at or near "THIS"' "$WORK/failed.log" || fail "the cause is not visible"
[ "$(bridge_image omb-a)" = "$old" ] || fail "the old version does not run"
installer "$VERSION" omb-a status || fail "the status is not good after the return"
message omb-a 2
installer 99.1.0 omb-a update --yes || fail "the update failed"
[[ "$(bridge_image omb-a)" == *:99.1.0@sha256:* ]] || fail "the new version does not run"
message omb-a 3
branded
if installer 99.1.0 omb-a install --answers "$WORK/external.ini" --yes --wait-minutes 1 >/dev/null; then :; else fail "a run after the update failed"; fi
pass "T-312 a migration fails and version $VERSION runs again; then 99.1.0 runs with the same route"

step "T-313 A database in the cluster: install, update with a dump, uninstall, install again"
installer "$VERSION" omb-b install --answers "$WORK/cnpg.ini" --yes || fail "the installation failed"
route omb-b
message omb-b 1
installer 99.1.0 omb-b update --yes || fail "the update failed"
[ "$(find "$WORK" -maxdepth 1 -name 'omb-before-update-*.dump' -size +1k -perm 600 | wc -l)" = 1 ] || fail "there is no dump"
message omb-b 2
installer 99.1.0 omb-b status || fail "the status is not good"
installer 99.1.0 omb-b uninstall --yes || fail "uninstall failed"
[ -z "$(k -n omb-b get deployments,services -l app.kubernetes.io/instance=omb,app.kubernetes.io/managed-by=Helm -o name | grep -v omb-db)" ] || fail "an object of the bridge stays"
if k -n omb-b get secret omb-credentials >/dev/null 2>&1; then fail "the passwords stay"; fi
k -n omb-b get clusters.postgresql.cnpg.io omb-db >/dev/null || fail "the database is gone"
installer 99.1.0 omb-b install --answers "$WORK/cnpg.ini" --yes || fail "the new installation failed"
message omb-b 3
pass "T-313 the dump is on this computer, and the kept database still has the route"

step "T-314 Uninstall and delete the data"
if installer 99.1.0 omb-b uninstall --delete-data < /dev/null; then fail "--delete-data works without a terminal"; fi
printf 'y\ndelete\n' | script -qec "$WORK/omb-installer-99.1.0/omb-install uninstall --kubernetes --context kind-$CLUSTER --namespace omb-b --delete-data" /dev/null \
  || fail "the removal failed"
eventually 90 bash -c "[ -z \"\$(kubectl --context kind-$CLUSTER -n omb-b get pods,pvc,secrets,services,deployments,configmaps -o name | grep -v kube-root-ca.crt)\" ]" \
  || { k -n omb-b get pods,pvc,secrets,services,configmaps; fail "an object stays"; }
k get namespace omb-b >/dev/null || fail "the namespace is gone"
pass "T-314 only the empty namespace stays"
echo
echo "All $PASSED end-to-end checks of the installer on Kubernetes passed."
