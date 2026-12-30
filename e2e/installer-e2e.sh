#!/usr/bin/env bash
# End-to-end test of the installer omb-install (deploy/installer). See docs/testing/test-catalog.md
# (T-293 to T-297, T-303 to T-306, T-326, T-339, T-347, T-385 and T-386).
#
# The script starts new servers as systemd containers (e2e/installer/Dockerfile) and installs the
# bridge from the archives in ARCHIVES. A RabbitMQ container is the message system.
#   MODE=online    T-293 install with an answer file, T-294 change and repeat, T-295 failed run
#   MODE=offline   T-296 install without network access from the offline archive, T-386 failed start of the database
#   MODE=ssh       T-297 install from this computer over SSH, with and without a sudo password
#                  T-306 remove the bridge and its data over SSH
#   MODE=update    T-303 failed update, T-304 interrupted and correct update, T-305 uninstall and install again
#   MODE=branding  T-326 branding of the web UI: install, repeat, wrong setting, remove
#   MODE=users     T-339 more users of the web UI: install, new role, remove; T-347 a killed run
#   MODE=https     T-385 only HTTPS: self-signed certificate, your own certificate, update, and back to HTTP
#   MODE=all       all of them (default)
# Prerequisites: docker, python3, curl, openssl, ssh; the host image; the archives of dev/build-installer.py with
# an image in the registry REGISTRY; and the image rabbitmq:4.4.1-management (RABBIT_IMAGE).
#   docker run -d -p 5000:5000 registry:3
#   docker build -t localhost:5000/omb:<version> . && docker push localhost:5000/omb:<version>
#   dev/build-installer.py --digest <digest of the push> --out target/installer --offline amd64 \
#     --bridge-source localhost:5000/omb --no-tls-verify
# MODE=update makes two later versions from this image and pushes them to PUSH_REGISTRY. They have the
# PostgreSQL image OTHER_POSTGRES, to test the change of the database image.
# Behind a proxy, PROXY is its URL as seen from a container.
# Ubuntu: build the host image with e2e/installer/Dockerfile.ubuntu. Its ufw is active.
# Usage: MODE=online HOST_IMAGE=omb-e2e/installer-rocky9 e2e/installer-e2e.sh
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION="$(dev/release.sh version)"
MODE=${MODE:-all}
HOST_IMAGE=${HOST_IMAGE:-omb-e2e/installer-rocky9}
RABBIT_IMAGE=${RABBIT_IMAGE:-rabbitmq:4.4.1-management}
POSTGRES_NAME=${POSTGRES_NAME:-docker.io/library/postgres}
ARCHIVES=${ARCHIVES:-target/installer}
GATEWAY=$(docker network inspect bridge --format '{{(index .IPAM.Config 0).Gateway}}')
REGISTRY=${REGISTRY:-$GATEWAY:5000}
PUSH_REGISTRY=${PUSH_REGISTRY:-localhost:5000}
OTHER_POSTGRES=${OTHER_POSTGRES:-18.6}
PROXY=${PROXY:-}
NAME=${NAME:-omb-installer-$MODE}
FOLDER=/root/omb-installer-$VERSION
# A password with the characters that a shell, YAML, Jinja and systemd change.
RABBIT_PASSWORD="r{{ 1+1 }}'\"\$x %n\\ #"
ADMIN_PASSWORD="admin {{ x }} \$1 %h"
PASSED=0
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

step() { echo; echo "=== $*"; }
pass() { echo "PASS: $*"; PASSED=$((PASSED + 1)); }
fail() { echo "FAIL: $*"; exit 1; }
# docker exec has the umask 0. A login on a server has 022.
on() { docker exec -i "$HOST" sh -c 'umask 022; exec "$@"' sh "$@"; }
address() { docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$1"; }
eventually() {
  local end=$((SECONDS + $1)); shift
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -ge $end ] && return 1
    sleep 1
  done
}
# With HTTPS, curl trusts only the certificate in TLS and uses the name of the host.
TLS=()
https() { TLS=(--cacert "$1" --resolve "bridge01.example.com:$2:$(address "$HOST")"); }
base_url() { if [ ${#TLS[@]} -gt 0 ]; then echo "https://bridge01.example.com:$1"; else echo "http://$(address "$HOST"):$1"; fi; }
web() { curl -sf --noproxy '*' ${TLS[@]+"${TLS[@]}"} "$@"; }
api() { curl -s --noproxy '*' ${TLS[@]+"${TLS[@]}"} -u "ops:$ADMIN_PASSWORD" "$@"; }
rabbit() { curl -sf --noproxy '*' -u "omb:$RABBIT_PASSWORD" -H 'content-type: application/json' "$@"; }
queue_has() { [ "$(rabbit "http://$(address "$RABBIT"):15672/api/queues/%2F/$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["messages"])')" -ge "$2" ]; }

# start_systemd <name> [docker options]: starts a host image with systemd and cgroups v2.
# Without a limit for core dumps, because systemd 259 (Ubuntu 26.04) does not start with a limit of 0.
start_systemd() {
  local name=$1; shift
  if docker run --rm --entrypoint grep "$HOST_IMAGE" -q '^VERSION_ID="8' /etc/os-release; then
    # Version 8 starts with the cgroups of this computer. With its own part of them, it is as on a server.
    docker run -d --name "$name" --privileged --cgroupns=private --tmpfs /run --tmpfs /run/lock -v /var/lib/containers "$@" "$HOST_IMAGE" >/dev/null
  elif [ "$(docker info --format '{{.CgroupVersion}}')" = 2 ]; then
    docker run -d --name "$name" --privileged --ulimit core=-1 --cgroupns=private --tmpfs /run --tmpfs /run/lock -v /var/lib/containers \
      "$@" "$HOST_IMAGE" >/dev/null
  else
    docker run -d --name "$name" --privileged --ulimit core=-1 --tmpfs /run --tmpfs /run/lock -v /var/lib/containers \
      -v "$PWD/e2e/rhel/cgroup2-init.sh:/cgroup2-init.sh:ro" "$@" "$HOST_IMAGE" /cgroup2-init.sh "$name" >/dev/null
  fi
}
# new_host <name> [docker options]: a new server without Podman, and a RabbitMQ in the same network.
new_host() {
  HOST=$1; shift
  TLS=()
  RABBIT=$HOST-rabbitmq
  docker rm -f -v "$HOST" "$RABBIT" >/dev/null 2>&1 || true
  docker run -d --name "$RABBIT" "$@" -e RABBITMQ_DEFAULT_USER=omb -e RABBITMQ_DEFAULT_PASS="$RABBIT_PASSWORD" "$RABBIT_IMAGE" >/dev/null
  start_systemd "$HOST" --hostname bridge01.example.com "$@"
  if ubuntu; then
    eventually 60 on systemctl is-active ufw || fail "the host $HOST did not start"
    on ufw allow OpenSSH >/dev/null
    on ufw status | grep -q "Status: active" || fail "ufw is not active"
  else
    eventually 60 on systemctl is-active firewalld || fail "the host $HOST did not start"
  fi
  on sh -c 'mkdir -p /etc/containers/containers.conf.d /etc/containers/registries.conf.d && cat > /etc/containers/registries.conf.d/50-e2e.conf' <<EOF
[[registry]]
location = "$REGISTRY"
insecure = true
EOF
  if [ -n "$PROXY" ]; then
    printf '[engine]\nenv = ["HTTPS_PROXY=%s", "NO_PROXY=%s"]\n' "$PROXY" "$GATEWAY" \
      | on sh -c 'mkdir -p /etc/containers/containers.conf.d && cat > /etc/containers/containers.conf.d/51-e2e-proxy.conf'
    if ubuntu; then
      echo "Acquire::https::Proxy \"$PROXY\";" | on sh -c 'cat > /etc/apt/apt.conf.d/90proxy'
    else
      on sh -c "echo proxy=$PROXY >> /etc/dnf/dnf.conf"
    fi
  fi
}
version_8() { docker exec "$HOST" grep -q '^VERSION_ID="8' /etc/os-release; }
ubuntu() { docker exec "$HOST" grep -q '^ID=ubuntu' /etc/os-release; }
# port_open <port>: examines the rules of the firewall. The rules of ufw have the port in the container.
# Thus only check_bridge shows that ufw opens the port of the host.
port_open() {
  if ubuntu; then on ufw show added | grep -q "route allow .* port 8080 .*Open Message Bridge"; else
    on firewall-cmd --permanent --list-ports | grep -qw "$1/tcp"; fi
}

# The host can be without tar, thus Docker unpacks the archive.
unpack() { docker cp -q - "$HOST:/root" < "$1"; }

# answers [<port>]: the answer file. The passwords are in files next to it.
answers() {
  printf '%s\n' "$RABBIT_PASSWORD" > "$WORK/rabbit"
  printf '%s\n' "$ADMIN_PASSWORD" > "$WORK/admin"
  cat > "$WORK/answers.ini" <<EOF
[database]
type = container
[rabbitmq]
enabled = yes
host = $(address "$RABBIT")
password-file = rabbit
[web]
port = ${1:-8080}
admin-user = ops
admin-password-file = admin
$2
EOF
}
# branding: the section for the example in the archive. The files are next to the answer file.
branding() {
  tar -xzf "$ARCHIVES/omb-installer-$VERSION.tar.gz" -C "$WORK" --strip-components=1 "omb-installer-$VERSION/branding-example"
  printf '[branding]\nfolder = branding-example\n'
}
# check_branding [<port>]: the login page has the title and the logo of the example.
check_branding() {
  local base page logo
  base=$(base_url "${1:-8080}")
  page=$(web "$base/login") || fail "no login page"
  grep -q "ACME Message Hub" <<<"$page" || fail "the login page does not have the title of the branding"
  logo=$(grep -o '/branding/assets/logo\.svg[^"]*' <<<"$page" | head -1)
  web "$base$logo" | cmp - dev/branding-example/logo.svg || fail "the logo is different"
}
# user_code <user> <password> <path>: the HTTP status of a request with this login.
user_code() { curl -s --noproxy '*' -u "$1:$2" -o /dev/null -w '%{http_code}' "http://$(address "$HOST"):8080$3"; }
images() { printf '[images]\nbridge = %s/omb\npostgres = %s\n' "$REGISTRY" "$POSTGRES_NAME"; }
installer() { on env HTTPS_PROXY="$PROXY" NO_PROXY="$GATEWAY" "$FOLDER/omb-install" "$@"; }

# A message goes through a route that the configuration API makes with the password of the installation.
check_bridge() {
  local port=$1 base
  base=$(base_url "$port")
  [ "$(api -o /dev/null -w '%{http_code}' "$base/api/config/mode")" = 200 ] || fail "the administrator cannot log in"
  [ "$(curl -s --noproxy '*' ${TLS[@]+"${TLS[@]}"} -u ops:wrong -o /dev/null -w '%{http_code}' "$base/api/config/mode")" = 401 ] || fail "a wrong password works"
  eventually 60 rabbit "http://$(address "$RABBIT"):15672/api/overview" || fail "RabbitMQ did not start"
  for q in e2e.in e2e.out; do rabbit -X PUT "http://$(address "$RABBIT"):15672/api/queues/%2F/$q" -d '{"durable":true}'; done
  api -f -X PUT -H 'content-type: application/yaml' "$base/api/config?comment=e2e" --data-binary @- >/dev/null <<'EOF' || fail "the route was refused"
omb:
  routes:
    - id: e2e
      source: {type: rabbitmq, queue: e2e.in}
      target: {type: rabbitmq, queue: e2e.out}
EOF
  message 1
}

# message <n>: message number n goes through the route.
message() {
  rabbit -X POST "http://$(address "$RABBIT"):15672/api/exchanges/%2F/amq.default/publish" \
    -d "{\"properties\":{\"delivery_mode\":2,\"message_id\":\"e2e-$1\"},\"routing_key\":\"e2e.in\",\"payload\":\"hello\",\"payload_encoding\":\"string\"}" >/dev/null
  eventually 60 queue_has e2e.out "$1" || fail "message $1 did not arrive"
}

# own_certificate <name>: a certificate of an internal CA, as <name>.crt and <name>.key next to the answer file.
own_certificate() {
  [ -f "$WORK/ca.key" ] || openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj "/CN=e2e CA" -keyout "$WORK/ca.key" -out "$WORK/ca.crt" 2>/dev/null
  openssl req -newkey rsa:2048 -nodes -subj "/CN=$1" -keyout "$WORK/$1.key" -out "$WORK/$1.csr" 2>/dev/null
  printf 'subjectAltName=DNS:bridge01.example.com\n' > "$WORK/names"
  openssl x509 -req -in "$WORK/$1.csr" -CA "$WORK/ca.crt" -CAkey "$WORK/ca.key" -CAcreateserial -days 365 -extfile "$WORK/names" -out "$WORK/$1.crt" 2>/dev/null
  # The certificate of the host first, then its CA.
  cat "$WORK/ca.crt" >> "$WORK/$1.crt"
}
# no_key_on_the_host: the key of the web UI is only in the store of the Podman secrets.
no_key_on_the_host() {
  local part
  part=$(on podman secret inspect --showsecret --format '{{.SecretData}}' omb-web.tls-key | sed -n 2p)
  [ ${#part} -gt 20 ] || fail "there is no key"
  # With -q, a folder that is missing does not hide a file with the key.
  if on grep -rqF -- "$part" /etc /var/lib/omb-installer /var/log /var/tmp /tmp /dev/shm /root/.ansible 2>/dev/null; then fail "the key is in a file of the host"; fi
}

no_passwords_on_the_host() {
  for secret in "$RABBIT_PASSWORD" "$ADMIN_PASSWORD" "$(on podman secret inspect --showsecret --format '{{.SecretData}}' omb-db-password 2>/dev/null)"; do
    if on grep -rqF -- "$secret" /etc/containers /etc/systemd /etc/omb /var/lib/omb-installer /var/log /var/tmp /tmp /root/.ansible /home 2>/dev/null; then
      fail "a password is in a file of the host"
    fi
  done
}

online() {
  step "T-293 Install on a new server with an answer file"
  new_host "$NAME-online"
  unpack "$ARCHIVES/omb-installer-$VERSION.tar.gz"
  answers 8080 "$(images)"
  if on "$FOLDER/omb-install" status >/dev/null; then fail "status is good before the installation"; fi
  on "$FOLDER/omb-install" check | tee "$WORK/check.log"
  if on sh -c "command -v podman" >/dev/null; then fail "check installed a package"; fi
  if on test -e /var/lib/omb-installer; then fail "check wrote a file"; fi
  docker cp -q "$WORK" "$HOST:/root/answers"
  installer install --answers /root/answers/answers.ini --yes | tee "$WORK/install.log" || fail "the installation failed"
  grep -q "Web UI: http://bridge01.example.com:8080 (user ops)" "$WORK/install.log" || fail "no web UI address"
  on rm -rf /root/answers
  check_bridge 8080
  no_passwords_on_the_host
  port_open 8080 || fail "port 8080 is not open in the firewall"
  if on systemctl is-enabled podman-auto-update.timer >/dev/null; then fail "the automatic update is on"; fi
  on "$FOLDER/omb-install" status || fail "the status is not good"
  pass "T-293 $(on sh -c '. /etc/os-release && echo $PRETTY_NAME'): packages, images, bridge, administrator, route and status"

  step "T-294 A second run changes the port and keeps the database and the passwords"
  before=$(on podman secret inspect --showsecret --format '{{.SecretData}}' omb-db-password)
  answers 9090 "$(images)"
  docker cp -q "$WORK" "$HOST:/root/answers"
  sed -i '/password-file/d' "$WORK/answers.ini"
  docker cp -q "$WORK/answers.ini" "$HOST:/root/answers.ini"
  installer install --answers /root/answers.ini --yes || fail "the second run failed"
  [ "$(on podman secret inspect --showsecret --format '{{.SecretData}}' omb-db-password)" = "$before" ] || fail "the database password changed"
  base=http://$(address "$HOST"):9090
  api "$base/api/config?format=yaml" | grep -q "e2e.in" || fail "the route is lost"
  if api -m 5 -o /dev/null "http://$(address "$HOST"):8080/login"; then fail "the old port 8080 still answers"; fi
  if ! ubuntu && { on firewall-cmd --list-ports | grep -qw 8080/tcp || port_open 8080; }; then
    fail "the old port 8080 is still open in firewalld"
  fi
  port_open 9090 || fail "port 9090 is not open in the firewall"
  id=$(on podman inspect --format '{{.Id}}' omb)
  installer install --answers /root/answers.ini --yes > "$WORK/same.log" || fail "the third run failed"
  [ "$(on podman inspect --format '{{.Id}}' omb)" = "$id" ] || fail "a run without a change restarted the bridge"
  installer install --answers /root/answers/answers.ini --yes > "$WORK/same.log" || fail "the fourth run failed"
  [ "$(on podman inspect --format '{{.Id}}' omb)" = "$id" ] || fail "a run with the same passwords restarted the bridge"
  on "$FOLDER/omb-install" status || fail "the status is not good"
  pass "T-294 port 9090, same database password, the route is still there, and a run without a change does not restart the bridge"

  step "T-295 A run that fails tells the cause, and the next run corrects it"
  new_host "$NAME-online"
  unpack "$ARCHIVES/omb-installer-$VERSION.tar.gz"
  answers 8080 "$(images)"
  docker cp -q "$WORK" "$HOST:/root/answers"
  # The unit of the bridge cannot start.
  on sh -c 'mkdir -p /etc/systemd/system/omb.service.d && printf "[Service]\nExecStartPre=/bin/false\n" > /etc/systemd/system/omb.service.d/e2e.conf'
  if installer install --answers /root/answers/answers.ini --yes > "$WORK/failed.log" 2>&1; then fail "the installation did not fail"; fi
  grep -q "ERROR: the installation failed" "$WORK/failed.log" || { cat "$WORK/failed.log"; fail "no clear error"; }
  cat "$WORK/failed.log"
  if on "$FOLDER/omb-install" status > "$WORK/status.log"; then fail "status is good after a failure"; fi
  grep -q "installing" "$WORK/status.log" || fail "status does not show the failed run"
  on rm -r /etc/systemd/system/omb.service.d
  installer install --answers /root/answers/answers.ini --yes || fail "the repeated run failed"
  check_bridge 8080
  pass "T-295 the failed run shows the cause, and the same command then installs the bridge"
}

offline() {
  step "T-296 Install without network access from the offline archive"
  # The packages come from the package source of the customer. Here, a run with network installs them first.
  new_host "$NAME-offline"
  if ubuntu; then
    on sh -c 'apt-get -qq update && DEBIAN_FRONTEND=noninteractive apt-get -qq -y install podman aardvark-dns ansible-core' >/dev/null
  else
    on dnf -y -q install podman $(version_8 && echo podman-plugins) container-selinux ansible-core >/dev/null
  fi
  docker commit "$HOST" "$NAME-prepared" >/dev/null
  docker network inspect omb-installer-internal >/dev/null 2>&1 || docker network create --internal omb-installer-internal >/dev/null
  PROXY="" HOST_IMAGE="$NAME-prepared" new_host "$NAME-offline" --network omb-installer-internal
  if on curl -s -m 5 -o /dev/null https://ghcr.io; then fail "the host has internet access"; fi
  unpack "$ARCHIVES/omb-installer-$VERSION-offline-$(docker version --format '{{.Server.Arch}}').tar.gz"
  answers 8080 ""
  docker cp -q "$WORK" "$HOST:/root/answers"
  on "$FOLDER/omb-install" check --answers /root/answers/answers.ini || fail "check failed"
  on "$FOLDER/omb-install" install --answers /root/answers/answers.ini --yes || fail "the installation failed"
  check_bridge 8080
  on systemctl restart omb.service || fail "the bridge does not start again without network access"
  if version_8; then
    on systemctl stop omb.service
    if on systemctl is-failed -q omb.service; then fail "the bridge does not stop correctly"; fi
    # A scope of systemd stops without the order of the services.
    if on systemctl list-units --no-legend 'libpod-*.scope' | grep .; then fail "a container is in a scope of systemd"; fi
    on systemctl start omb.service || fail "the bridge does not start again"
  fi
  on "$FOLDER/omb-install" status || fail "the status is not good"
  pass "T-296 images from the archive, bridge and restart without network access"

  step "T-386 The bridge starts also when the first start of the database fails"
  on systemctl stop omb.service omb-postgres.service
  on sh -c 'mkdir -p /etc/systemd/system/omb-postgres.service.d && cat > /etc/systemd/system/omb-postgres.service.d/e2e.conf && systemctl daemon-reload' <<'EOF'
[Service]
ExecStartPre=/bin/sh -c 'test -e /run/e2e-failed || { touch /run/e2e-failed; exit 1; }'
EOF
  # As at the start of the host: the services start, and nobody waits for the result.
  on systemctl start --no-block omb-postgres.service omb.service
  eventually 20 on test -e /run/e2e-failed || fail "the start of the database did not fail"
  eventually 120 on systemctl is-active -q omb.service || { on systemctl status --no-pager omb-postgres.service omb.service || true; fail "the bridge stays off"; }
  message 2
  on "$FOLDER/omb-install" status || fail "the status is not good"
  on systemctl stop omb-postgres.service
  if on systemctl is-active -q omb.service; then fail "a stop of the database does not stop the bridge"; fi
  on sh -c 'rm -r /etc/systemd/system/omb-postgres.service.d && systemctl daemon-reload && systemctl start omb.service' || fail "the bridge does not start again"
  message 3
  pass "T-386 the bridge starts after a failed first start of the database, and stops together with the database"
}

over_ssh() {
  step "T-297 Install from this computer over SSH"
  ssh-keygen -q -t ed25519 -N '' -f "$WORK/key"
  mkdir "$WORK/bin"
  # The options of the test in the place of an entry in ~/.ssh/config.
  printf '#!/bin/sh\nexec %s -i %s -o UserKnownHostsFile=%s -o StrictHostKeyChecking=accept-new "$@"\n' \
    "$(command -v ssh)" "$WORK/key" "$WORK/known" > "$WORK/bin/ssh"
  chmod +x "$WORK/bin/ssh"
  tar -xzf "$ARCHIVES/omb-installer-$VERSION.tar.gz" -C "$WORK"
  new_host "$NAME-ssh"
  on sh -c 'install -d -m 700 -o admin -g admin ~admin/.ssh && cat > ~admin/.ssh/authorized_keys && chown admin: ~admin/.ssh/authorized_keys' < "$WORK/key.pub"
  # As on a hardened host: sudo needs a password and makes its own terminal.
  on sh -c 'echo "admin:sudo-e2e" | chpasswd && echo "Defaults use_pty" > /etc/sudoers.d/e2e'
  eventually 30 on sh -c 'systemctl is-active sshd || systemctl is-active ssh'
  answers 8080 "$(images; branding)"
  # Your own certificate also goes over SSH.
  own_certificate own
  sed -i 's/^port = 8080$/https = yes\nport = 8443\ncertificate = own.crt\ncertificate-key = own.key/' "$WORK/answers.ini"
  https "$WORK/own.crt" 8443
  # The last run of this session has questions, and an empty answer keeps the certificate and the branding.
  PATH="$WORK/bin:$PATH" python3 e2e/installer/ssh-session.py "$WORK/omb-installer-$VERSION/omb-install" \
    "$(address "$HOST")" "$WORK/answers.ini" sudo-e2e || fail "the installation over SSH failed"
  check_bridge 8443
  check_branding 8443
  no_passwords_on_the_host
  if on sh -c 'ls -d /var/tmp/omb-installer.*' 2>/dev/null; then fail "the copy of the installer is still on the host"; fi
  # Without a sudo password, no terminal is necessary.
  on sh -c 'echo "admin ALL=(ALL) NOPASSWD: ALL" > /etc/sudoers.d/e2e-admin'
  PATH="$WORK/bin:$PATH" "$WORK/omb-installer-$VERSION/omb-install" install --host "$(address "$HOST")" --user admin \
    --answers "$WORK/answers.ini" --yes < /dev/null || fail "the run without a terminal failed"
  pass "T-297 check, install and status over SSH, with and without a sudo password, no copy left on the host"

  step "T-306 Remove the bridge and its data over SSH"
  on rm /etc/sudoers.d/e2e-admin
  PATH="$WORK/bin:$PATH" python3 e2e/installer/ssh-session.py "$WORK/omb-installer-$VERSION/omb-install" \
    "$(address "$HOST")" delete-data sudo-e2e || fail "the removal over SSH failed"
  if on sh -c 'ls -d /etc/omb /var/lib/omb /var/lib/omb-installer /var/log/omb-installer.log /var/tmp/omb-installer.*' 2>/dev/null; then
    fail "a file is still on the host"
  fi
  [ -z "$(on podman volume ls -q)$(on podman secret ls -q)$(on podman ps -aq)$(on podman images -q)" ] || fail "a Podman object stays"
  if ubuntu && on ufw show added | grep "Open Message Bridge"; then fail "a rule stays in ufw"; fi
  pass "T-306 no data, passwords, containers or images stay on the host"
}

# later_version <version> <migration file>...: an image and an archive of a later version with new tables.
later_version() {
  local version=$1 image="$PUSH_REGISTRY/omb:$1" digest file; shift
  file=$WORK/omb-installer-$version
  # A different test can have the same versions.
  rm -rf "$WORK/$version" "$file"
  mkdir "$WORK/$version" "$file"
  cp "$@" "$WORK/$version/"
  printf 'FROM %s\nCOPY *.sql /app/BOOT-INF/classes/db/migration/\n' "$PUSH_REGISTRY/omb:$VERSION" > "$WORK/$version/Dockerfile"
  docker build -q -t "$image" "$WORK/$version" >/dev/null
  docker push -q "$image" >/dev/null
  digest=$(skopeo inspect --tls-verify=false --format '{{.Digest}}' "docker://$image")
  tar -xzf "$ARCHIVES/omb-installer-$VERSION.tar.gz" -C "$file" --strip-components=1
  python3 - "$file/release.json" "$version" "$digest" "$OTHER_POSTGRES" "$(skopeo inspect --format '{{.Digest}}' "docker://$POSTGRES_NAME:$OTHER_POSTGRES")" <<'EOF'
import json, sys
path, version, digest, postgres, postgres_digest = sys.argv[1:]
data = json.load(open(path))
data["version"] = version
data["images"]["bridge"].update(tag=version, digest=digest)
data["images"]["postgres"].update(tag=postgres, digest=postgres_digest)
json.dump(data, open(path, "w"))
EOF
  tar -cf - -C "$WORK" "omb-installer-$version" | docker cp -q - "$HOST:/root"
}
later() { local version=$1; shift; on env HTTPS_PROXY="$PROXY" NO_PROXY="$GATEWAY" "/root/omb-installer-$version/omb-install" "$@"; }
unit_image() {
  if version_8; then on sed -n 's/^Image=//p' "/etc/systemd/system/$1.service"; else
    on sed -n 's/^Image=//p' "/etc/containers/systemd/$1.container"; fi
}
# runs_image <container> <reference>: Podman shows the digest of the reference, but not its tag.
runs_image() { [ "$(on podman inspect --format '{{.ImageName}}' "$1" 2>/dev/null | sed 's/.*@//')" = "${2##*@}" ]; }
database() { on podman exec omb-postgres psql -U omb -d omb -Atc "$1"; }
dumps() { on sh -c 'ls /var/lib/omb/backup | grep -c "^before-update-" || true'; }

update() {
  step "T-303 A failed update goes back to the old version"
  new_host "$NAME-update"
  unpack "$ARCHIVES/omb-installer-$VERSION.tar.gz"
  answers 8080 "$(images; branding)"
  echo 'CREATE TABLE E2E_NEW (ID INT);' > "$WORK/V9001__e2e.sql"
  echo 'THIS IS NOT SQL;' > "$WORK/V9002__e2e.sql"
  later_version 99.1.0 "$WORK/V9001__e2e.sql"
  later_version 99.2.0 "$WORK/V9001__e2e.sql" "$WORK/V9002__e2e.sql"
  docker cp -q "$WORK" "$HOST:/root/answers"
  installer install --answers /root/answers/answers.ini --yes > "$WORK/install.log" || { cat "$WORK/install.log"; fail "the installation failed"; }
  on rm -rf /root/answers
  check_bridge 8080
  local old old_postgres password
  old=$(unit_image omb); old_postgres=$(unit_image omb-postgres)
  password=$(on podman secret inspect --showsecret --format '{{.SecretData}}' omb-db-password)
  on "/root/omb-installer-99.1.0/omb-install" check || fail "check of the later version failed"
  if later 99.2.0 install --answers /dev/null --yes; then fail "install replaced a different version"; fi
  if later 99.2.0 update --yes > "$WORK/failed.log" 2>&1; then fail "the update did not fail"; fi
  cat "$WORK/failed.log"
  grep -q "ERROR: the update to 99.2.0 failed.*Version $VERSION runs again" "$WORK/failed.log" || fail "no clear error"
  [ "$(database "SELECT COUNT(*) FROM pg_tables WHERE tablename = 'e2e_new'")" = 1 ] || fail "the new version did not change the database"
  [ "$(unit_image omb) $(unit_image omb-postgres)" = "$old $old_postgres" ] || fail "the units are not the old units"
  runs_image omb "$old" || fail "the old version does not run"
  [ "$(dumps)" = 1 ] || fail "there is no dump"
  on "$FOLDER/omb-install" status || fail "the status is not good"
  check_branding
  message 2
  pass "T-303 a migration fails, version $VERSION runs again with the changed database, and a message goes through"

  step "T-304 An interrupted update goes back, and the next update installs the new version"
  later 99.1.0 update --yes > "$WORK/stopped.log" 2>&1 & local run=$!
  eventually 120 grep -q "Start the bridge" "$WORK/stopped.log" || fail "the update did not start the bridge"
  on pkill -HUP -f "omb_install.py update"
  if wait $run; then fail "the update did not stop"; fi
  tail -5 "$WORK/stopped.log"
  grep -q "Version $VERSION runs again" "$WORK/stopped.log" || fail "the interrupted update did not go back"
  message 3
  later 99.1.0 update --yes || fail "the update failed"
  on "/root/omb-installer-99.1.0/omb-install" status | tee "$WORK/status.log" || fail "the status is not good"
  grep -q "Version    99.1.0 (installed" "$WORK/status.log" || fail "the version is not 99.1.0"
  runs_image omb-postgres "$(unit_image omb-postgres)" || fail "the database runs with the old image"
  [ "$(unit_image omb-postgres)" != "$old_postgres" ] || fail "the database image did not change"
  [ "$(on podman secret inspect --showsecret --format '{{.SecretData}}' omb-db-password)" = "$password" ] || fail "the database password changed"
  message 4
  check_branding
  no_passwords_on_the_host
  later 99.1.0 update --yes | grep -q "already installed" || fail "a second update is not a no-op"
  if installer update --yes; then fail "an older version was installed without --allow-older"; fi
  installer update --yes --allow-older > "$WORK/older.log" || { cat "$WORK/older.log"; fail "the return to version $VERSION failed"; }
  runs_image omb "$old" || fail "version $VERSION does not run"
  runs_image omb-postgres "$old_postgres" || fail "the old PostgreSQL image does not run"
  message 5
  pass "T-304 the update installs version 99.1.0 and PostgreSQL $OTHER_POSTGRES, the route and the passwords stay, and --allow-older returns to $VERSION"

  step "T-305 Uninstall keeps the data, and a new installation uses it"
  installer uninstall --yes || fail "uninstall failed"
  if on podman container exists omb || on podman network exists omb || on podman image exists "$old"; then fail "a Podman object stays"; fi
  [ "$(on podman images -q | wc -l)" = 0 ] || fail "an image stays"
  [ "$(on podman secret ls --format '{{.Name}}')" = omb-db-password ] || fail "wrong secrets stay"
  if on sh -c 'ls /etc/containers/systemd/omb* /etc/systemd/system/omb*' 2>/dev/null; then fail "a unit stays"; fi
  [ -z "$(on systemctl list-units --all --plain --no-legend 'omb*')" ] || fail "systemd still knows a unit"
  if port_open 8080; then fail "the port is still open"; fi
  docker cp -q "$WORK" "$HOST:/root/answers"
  installer install --answers /root/answers/answers.ini --yes || fail "the new installation failed"
  message 6
  pass "T-305 only the data stays, and the route works again after the new installation"
}

brand() {
  step "T-326 The branding of the web UI"
  new_host "$NAME-branding"
  unpack "$ARCHIVES/omb-installer-$VERSION.tar.gz"
  answers 8080 "$(images; branding)"
  docker cp -q "$WORK" "$HOST:/root/answers"
  installer install --answers /root/answers/answers.ini --yes | tee "$WORK/install.log" || fail "the installation failed"
  check_branding
  local id; id=$(on podman inspect --format '{{.Id}}' omb)
  installer install --answers /root/answers/answers.ini --yes > "$WORK/same.log" || fail "the second run failed"
  [ "$(on podman inspect --format '{{.Id}}' omb)" = "$id" ] || fail "a run without a change restarted the bridge"
  # A missing file stops before the first change.
  on mv /root/answers/branding-example/logo.svg /root/answers/logo.svg
  if installer install --answers /root/answers/answers.ini --yes > "$WORK/missing.log" 2>&1; then fail "a missing logo is accepted"; fi
  grep "ERROR: .*branding-example/logo.svg" "$WORK/missing.log" || fail "no clear error for a missing logo"
  check_branding
  on mv /root/answers/logo.svg /root/answers/branding-example/logo.svg
  # Only the bridge examines the colors.
  on sed -i 's/primary: "#c8102e"/primary: red/' /root/answers/branding-example/branding.yml
  if installer install --answers /root/answers/answers.ini --yes > "$WORK/color.log" 2>&1; then fail "a wrong color is accepted"; fi
  tail -30 "$WORK/color.log"
  grep -q "omb.branding.colors.primary" "$WORK/color.log" || fail "the output does not name the wrong setting"
  on sed -i 's/primary: red/primary: "#c8102e"/' /root/answers/branding-example/branding.yml
  installer install --answers /root/answers/answers.ini --yes > "$WORK/again.log" || fail "the corrected run failed"
  check_branding
  on sed -i '/^folder = /d' /root/answers/answers.ini
  installer install --answers /root/answers/answers.ini --yes | grep "REMOVE the branding" || fail "the plan does not show the removal"
  curl -sf --noproxy '*' "http://$(address "$HOST"):8080/login" | grep -q "Open Message Bridge" || fail "the default title is not back"
  [ -z "$(on sh -c 'ls -A /etc/omb/branding')" ] || fail "a branding file stays"
  pass "T-326 title and logo, no restart without a change, clear errors, and the removal"
}

https_only() {
  step "T-385 Only HTTPS, with a self-signed certificate"
  new_host "$NAME-https"
  unpack "$ARCHIVES/omb-installer-$VERSION.tar.gz"
  answers 8080 "$(images)"
  # Without a port, HTTPS has the port 8443.
  sed -i 's/^port = 8080$/https = yes/' "$WORK/answers.ini"
  docker cp -q "$WORK" "$HOST:/root/answers"
  installer install --answers /root/answers/answers.ini --yes | tee "$WORK/install.log" || fail "the installation failed"
  grep -q "Web UI: https://bridge01.example.com:8443 (user ops)" "$WORK/install.log" || fail "no web UI address"
  if grep "does not show the certificate" "$WORK/install.log"; then fail "the certificate is different"; fi
  on cat /etc/omb/tls/web.crt > "$WORK/self.crt"
  grep -q "$(openssl x509 -in "$WORK/self.crt" -noout -fingerprint -sha256 | cut -d= -f2)" "$WORK/install.log" || fail "no fingerprint"
  https "$WORK/self.crt" 8443
  check_bridge 8443
  port_open 8443 || fail "port 8443 is not open in the firewall"
  local host; host=$(address "$HOST")
  if curl -s -m 5 --noproxy '*' -o /dev/null "http://$host:8080/"; then fail "there is an HTTP port"; fi
  [ "$(curl -s -m 5 --noproxy '*' -o /dev/null -w '%{http_code}' "http://$host:8443/login")" = 400 ] || fail "HTTP on the HTTPS port gives a page"
  web -D - -o /dev/null "$(base_url 8443)/login" | grep -i '^set-cookie:.*; Secure' || fail "the session cookie is not Secure"
  web -k "https://$host:8443/login" -o /dev/null || fail "the address does not work"
  on curl -sf http://127.0.0.1:8081/actuator/prometheus | grep '^omb_tls_certificate_expiry_seconds{.*system="web"' || fail "no metric for the certificate"
  no_passwords_on_the_host
  no_key_on_the_host
  on "$FOLDER/omb-install" status | tee "$WORK/status.log" || fail "the status is not good"
  grep -q "HTTPS      self-signed certificate, valid until" "$WORK/status.log" || fail "the status does not show the certificate"
  local id; id=$(on podman inspect --format '{{.Id}}' omb)
  installer install --answers /root/answers/answers.ini --yes > "$WORK/same.log" || fail "the second run failed"
  [ "$(on podman inspect --format '{{.Id}}' omb)" = "$id" ] || fail "a run without a change restarted the bridge"

  step "T-385 An update keeps the certificate, also after a failure"
  echo 'CREATE TABLE E2E_NEW (ID INT);' > "$WORK/V9001__e2e.sql"
  echo 'THIS IS NOT SQL;' > "$WORK/V9002__e2e.sql"
  later_version 99.1.0 "$WORK/V9001__e2e.sql"
  later_version 99.2.0 "$WORK/V9001__e2e.sql" "$WORK/V9002__e2e.sql"
  if later 99.2.0 update --yes > "$WORK/failed.log" 2>&1; then fail "the update did not fail"; fi
  grep -q "Version $VERSION runs again" "$WORK/failed.log" || { cat "$WORK/failed.log"; fail "the update did not go back"; }
  message 2
  web -o /dev/null "$(base_url 8443)/login" || fail "HTTPS does not work after the failed update"
  later 99.1.0 update --yes || fail "the update failed"
  message 3
  web -o /dev/null "$(base_url 8443)/login" || fail "the update changed the certificate"

  step "T-385 Your own certificate, and back to HTTP"
  own_certificate own; own_certificate other
  cp "$WORK/other.key" "$WORK/wrong.key"
  sed -i 's/^https = yes$/https = yes\ncertificate = own.crt\ncertificate-key = wrong.key/' "$WORK/answers.ini"
  on rm -rf /root/answers; docker cp -q "$WORK" "$HOST:/root/answers"
  if later 99.1.0 install --answers /root/answers/answers.ini --yes > "$WORK/wrong.log" 2>&1; then fail "a wrong key is accepted"; fi
  grep "ERROR: the key does not agree with the certificate" "$WORK/wrong.log" || fail "no clear error for a wrong key"
  web -o /dev/null "$(base_url 8443)/login" || fail "the failed run changed the certificate"
  on sed -i 's/wrong.key/own.key/' /root/answers/answers.ini
  later 99.1.0 install --answers /root/answers/answers.ini --yes | tee "$WORK/own.log" || fail "the run with your certificate failed"
  # curl knows only the CA. Thus the bridge also gives the certificate of the host.
  https "$WORK/ca.crt" 8443
  web -o /dev/null "$(base_url 8443)/login" || fail "the bridge does not use your certificate"
  on rm -rf /root/answers
  no_key_on_the_host
  sed -i '/^https = \|^certificate/d' "$WORK/answers.ini"
  docker cp -q "$WORK/answers.ini" "$HOST:/root/answers.ini"
  sed -i '/password-file/d' "$WORK/answers.ini"; docker cp -q "$WORK/answers.ini" "$HOST:/root/answers.ini"
  later 99.1.0 install --answers /root/answers.ini --yes | grep "REMOVE HTTPS" || fail "the plan does not show the removal of HTTPS"
  TLS=()
  web -o /dev/null "$(base_url 8080)/login" || fail "HTTP does not work"
  if on podman secret exists omb-web.tls-key || on test -e /etc/omb/tls/web.crt; then fail "the certificate or its key stays"; fi
  if ! ubuntu && port_open 8443; then fail "port 8443 is still open"; fi
  message 4
  pass "T-385 self-signed certificate, no HTTP port, update and return, your own certificate, and back to HTTP"
}

more_users() {
  step "T-339 More users of the web UI"
  new_host "$NAME-users"
  unpack "$ARCHIVES/omb-installer-$VERSION.tar.gz"
  # shellcheck disable=SC2016
  local anna='anna {{ 1 }} $HOME' eva=eva-secret id
  printf '%s\n' "$anna" > "$WORK/anna"
  printf '%s\n' "$eva" > "$WORK/eva"
  answers 8080 "$(images; printf '[user anna]\nrole = viewer\npassword-file = anna\n[user Eva.Smith]\nrole = operator\npassword-file = eva\n')"
  docker cp -q "$WORK" "$HOST:/root/answers"
  installer install --answers /root/answers/answers.ini --yes | tee "$WORK/install.log" || fail "the installation failed"
  [ "$(user_code ops "$ADMIN_PASSWORD" /audit)" = 200 ] || fail "the administrator cannot log in"
  [ "$(user_code anna "$anna" /)" = 200 ] || fail "anna cannot log in"
  [ "$(user_code anna wrong /)" = 401 ] || fail "a wrong password works"
  [ "$(user_code anna "$anna" /audit)" = 403 ] || fail "a viewer reads the audit log"
  [ "$(user_code eva.smith "$eva" /)" = 200 ] || fail "Eva.Smith cannot log in"
  if on grep -rqF -e "$anna" -e "$eva" /etc/containers /etc/systemd /etc/omb /var/lib/omb-installer /var/log /var/tmp 2>/dev/null; then
    fail "a password is in a file of the host"
  fi
  id=$(on podman inspect --format '{{.Id}}' omb)
  installer install --answers /root/answers/answers.ini --yes > "$WORK/same.log" || fail "the second run failed"
  [ "$(on podman inspect --format '{{.Id}}' omb)" = "$id" ] || fail "a run without a change restarted the bridge"
  # A new role without a password file: the password stays. The other user has no section any more.
  sed -i -e '/^password-file = \(anna\|eva\)$/d' -e 's/^role = viewer$/role = admin/' -e '/Eva.Smith/,$d' "$WORK/answers.ini"
  docker cp -q "$WORK/answers.ini" "$HOST:/root/answers/answers.ini"
  installer install --answers /root/answers/answers.ini --yes | tee "$WORK/change.log" || fail "the change failed"
  grep -q "REMOVE these users of the web UI.*: Eva.Smith" "$WORK/change.log" || fail "the plan does not show the removal"
  [ "$(user_code anna "$anna" /audit)" = 200 ] || fail "anna is not an administrator"
  [ "$(user_code eva.smith "$eva" /)" = 401 ] || fail "a removed user can log in"
  if on podman secret ls --format '{{.Name}}' | grep eva; then fail "the hash of a removed user stays"; fi
  pass "T-339 two users with their roles, no restart without a change, a new role with the old password, and the removal"

  step "T-347 A run that is killed before the restart of the bridge"
  sed -i '/^\[user anna\]$/,$s/^role = admin$/role = viewer/' "$WORK/answers.ini"
  docker cp -q "$WORK/answers.ini" "$HOST:/root/answers/answers.ini"
  installer install --answers /root/answers/answers.ini --yes > "$WORK/killed.log" 2>&1 &
  local run=$!
  local code=0
  on sh -c 'for _ in $(seq 1200); do
      if grep -q "roles: \[viewer\]" /etc/omb/application.yml; then pkill -9 -f "omb-install|ansible"; exit 0; fi
      sleep 0.1
    done; exit 3' || code=$?
  if [ "$code" = 3 ]; then cat "$WORK/killed.log"; fail "the installer did not write the new role"; fi
  wait "$run" && fail "the run was not killed"
  [ "$(user_code anna "$anna" /audit)" = 200 ] || fail "the bridge already restarted, thus the check shows nothing"
  installer install --answers /root/answers/answers.ini --yes > "$WORK/retry.log" || fail "the next run failed"
  [ "$(user_code anna "$anna" /audit)" = 403 ] || fail "anna keeps the old role after the next run"
  [ "$(user_code anna "$anna" /)" = 200 ] || fail "anna cannot log in"
  pass "T-347 the next run restarts the bridge, and the user has the new role"
}

case $MODE in
  https) https_only ;;
  users) more_users ;;
  branding) brand ;;
  update) update ;;
  online) online ;;
  offline) offline ;;
  ssh) over_ssh ;;
  all) online; offline; over_ssh; update; brand; more_users; https_only ;;
  *) fail "MODE is online, offline, ssh, update, branding, users, https or all" ;;
esac
echo
echo "All $PASSED end-to-end checks of the installer passed."
