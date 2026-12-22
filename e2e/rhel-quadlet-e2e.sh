#!/usr/bin/env bash
# End-to-end test of the Ansible role tokitaari.omb.omb_rhel (Podman Quadlet). See
# docs/testing/test-catalog.md (T-180 to T-186, T-200).
#
# The script runs a systemd container with Podman 5 as the target host and loads the images into
# its Podman. It applies the role with a PostgreSQL container and a RabbitMQ route, and checks the
# result.
# Target hosts: HOST_IMAGE=omb-e2e/systemd-podman (default, e2e/rhel/Dockerfile, Ubuntu) or
# HOST_IMAGE=omb-e2e/rocky9 (e2e/rhel/Dockerfile.rocky9, Rocky Linux 9). Rocky Linux 9 also checks
# the dnf and firewalld tasks of the role (T-200).
# SELinux cannot be enforcing in a container. TARGET=local runs all steps on this machine. Use it as
# root on a RHEL 9, Rocky Linux 9 or AlmaLinux 9 host or VM. Then the script also checks SELinux
# (T-203). docs/testing/rhel-vm.md describes the VM. The script pulls the published images, so the
# version in pom.xml must be released. Run it from a checkout of a release tag.
# OpenSCAP and the SCAP Security Guide are installed on the CIS Level 2 VM of
# e2e/rhel/rocky9-cis-l2.ks. With them, TARGET=local also scans the CIS Level 2 Server profile
# (with the waivers of e2e/rhel/cis-tailoring.xml) before and after the run. The test fails when the
# role breaks a rule that passed before (T-205). The results go to cis-results/. CIS_SCAN=0
# switches the scan off. CIS_SCAN=1 makes it necessary.
# Prerequisites (container): docker, and ansible-playbook with the collections containers.podman
# and ansible.posix (pip install ansible). The images omb:<version in pom.xml>,
# rabbitmq:4.4.1-management, registry:3 and the PostgreSQL image of the role defaults.
# Prerequisites (local): root, ansible-playbook with the same collections, python3, curl.
# Usage: e2e/rhel-quadlet-e2e.sh          (keeps the container omb-rhel after the run)
#        sudo TARGET=local e2e/rhel-quadlet-e2e.sh   (on a VM: sudo e2e/rhel-vm-test.sh)
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION="$(dev/release.sh version)"
HOST=omb-rhel
HOST_IMAGE=${HOST_IMAGE:-omb-e2e/systemd-podman}
TARGET=${TARGET:-container}
PG_IMAGE=$(sed -n 's/^omb_postgres_image: //p' deploy/ansible/roles/omb_rhel/defaults/main.yml)
CIS_SCAN=${CIS_SCAN:-auto}
CIS_PROFILE=xccdf_omb_profile_cis_podman
PASSED=0
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

step() { echo; echo "=== $*"; }
pass() { echo "PASS: $*"; PASSED=$((PASSED + 1)); }
fail() { echo "FAIL: $*"; exit 1; }
if [ "$TARGET" = local ]; then
  on() { "$@"; }
else
  # The cgroup namespace of systemd (e2e/rhel/cgroup2-init.sh), because "podman top" reads cgroup paths.
  on() { docker exec -i "$HOST" nsenter --target 1 --cgroup -- "$@"; }
fi
# start_systemd <name> [docker options]: starts a host image with systemd and cgroups v2.
# Without a limit for core dumps, because systemd 259 (Ubuntu 26.04) does not start with a limit of 0.
start_systemd() {
  local name=$1; shift
  if [ "$(docker info --format '{{.CgroupVersion}}')" = 2 ]; then
    docker run -d --name "$name" --privileged --ulimit core=-1 --cgroupns=private --tmpfs /run --tmpfs /run/lock -v /var/lib/containers \
      "$@" "$HOST_IMAGE" >/dev/null
  else
    docker run -d --name "$name" --privileged --ulimit core=-1 --tmpfs /run --tmpfs /run/lock -v /var/lib/containers \
      -v "$PWD/e2e/rhel/cgroup2-init.sh:/cgroup2-init.sh:ro" "$@" "$HOST_IMAGE" /cgroup2-init.sh "$name" >/dev/null
  fi
}
eventually() {
  local timeout=$1; shift
  local end=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -ge $end ] && return 1
    sleep 2
  done
}
rabbit() { on curl -sf -u omb:omb-secret -H 'content-type: application/json' "$@"; }
queue_messages() { rabbit "http://127.0.0.1:15672/api/queues/%2F/$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["messages"])'; }
queue_has_messages() { [ "$(queue_messages "$1")" -ge 1 ]; }
restarted_since() { [ "$(on systemctl show omb.service -p NRestarts --value)" -gt "$1" ]; }
bridge_healthy() { [ "$(on podman inspect --format '{{.State.Health.Status}}' omb)" = healthy ]; }
# The SCAP Security Guide data stream of this system, for example ssg-rl9-ds.xml on Rocky Linux 9.
cis_datastream() {
  local id version
  id=$(. /etc/os-release && echo "$ID") version=$(. /etc/os-release && echo "${VERSION_ID%%.*}")
  case $id in rocky) id=rl ;; esac
  echo "/usr/share/xml/scap/ssg/content/ssg-$id$version-ds.xml"
}
# oscap exits with 2 when rules fail; that is a result, not an error.
# The scan uses the PATH of root: root_path_all_dirs and no_dirs_unowned_by_root check the PATH of
# the scan, and sudo e2e/rhel-vm-test.sh adds the user's ~/.local/bin for Ansible.
cis_scan() {
  env PATH=/usr/sbin:/usr/bin "$(command -v oscap)" xccdf eval --tailoring-file e2e/rhel/cis-tailoring.xml --profile "$CIS_PROFILE" --results "cis-results/$1.xml" "${@:2}" "$(cis_datastream)" >/dev/null \
    || [ $? = 2 ] || fail "oscap scan '$1' failed"
}
playbook() {
  ANSIBLE_COLLECTIONS_PATH="$WORK/collections" ANSIBLE_HOST_KEY_CHECKING=False ANSIBLE_NOCOLOR=1 \
    ansible-playbook -i "$WORK/inventory.yml" deploy/ansible/playbooks/rhel.yml "$@"
}

if [ "$TARGET" = local ]; then
  step "Target host: this machine ($(cat /etc/redhat-release 2>/dev/null || uname -sr))"
  [ "$(id -u)" = 0 ] || fail "TARGET=local needs root"
  # ausearch takes the start time as two arguments, date and time, in the locale's format.
  STARTED="$(date '+%x') $(date '+%T')"
  if [ "$CIS_SCAN" != 0 ] && command -v oscap >/dev/null && [ -f "$(cis_datastream)" ]; then
    step "CIS Level 2 Server scan before the role ($(basename "$(cis_datastream)"), takes some minutes)"
    rm -rf cis-results && mkdir cis-results
    cis_scan before
  elif [ "$CIS_SCAN" = 1 ]; then
    fail "CIS_SCAN=1, but oscap or $(cis_datastream) is missing (dnf install openscap-scanner scap-security-guide)"
  else
    CIS_SCAN=0
  fi
  # The test checks /etc/redhat-release for T-200; Podman comes from the role's dnf task, so pull
  # the images after the first playbook run (see below).
else
  step "Target host: systemd container with Podman"
  docker rm -f -v "$HOST" >/dev/null 2>&1 || true
  docker image inspect "$HOST_IMAGE" >/dev/null 2>&1 || fail "build $HOST_IMAGE first (see the header of e2e/rhel/Dockerfile or Dockerfile.rocky9)"
  start_systemd "$HOST"
  eventually 60 on systemctl is-system-running --wait || on systemctl is-system-running || true
  for image in "omb:$VERSION" rabbitmq:4.4.1-management "${PG_IMAGE%@*}" registry:3; do
    docker save "$image" | docker exec -i "$HOST" podman load -q >/dev/null
  done
  # The role refers to the published image name and the pinned PostgreSQL digest; tag the local copies.
  on podman tag "docker.io/library/omb:$VERSION" "ghcr.io/tokitaari/omb:$VERSION"
  pg_id=$(on podman image inspect --format '{{.Id}}' "${PG_IMAGE%@*}")
fi
# A test broker on the bridge's network, as a Quadlet of its own (not part of the role).
on mkdir -p /etc/containers/systemd
on sh -c 'cat > /etc/containers/systemd/rabbitmq.container' <<'EOF'
[Container]
Image=docker.io/library/rabbitmq:4.4.1-management
ContainerName=rabbitmq
Network=omb.network
PublishPort=127.0.0.1:15672:15672
Environment=RABBITMQ_DEFAULT_USER=omb
Environment=RABBITMQ_DEFAULT_PASS=omb-secret
Tmpfs=/var/lib/rabbitmq:rw,mode=1777
EOF

mkdir -p "$WORK/collections/ansible_collections/tokitaari"
ln -s "$PWD/deploy/ansible" "$WORK/collections/ansible_collections/tokitaari/omb"
cat > "$WORK/inventory.yml" <<EOF
omb:
  hosts:
    $HOST:
      ansible_connection: $([ "$TARGET" = local ] && echo local || echo community.docker.docker)
      ansible_python_interpreter: /usr/bin/python3
      omb_database: container
      omb_database_password: db-secret-e2e
$([ "$TARGET" = local ] || printf '      # The local copy of the pinned PostgreSQL image (the test host cannot pull).\n      omb_postgres_image: %s\n' "$pg_id")
      omb_auto_update: true
      omb_environment:
        RABBITMQ_HOST: rabbitmq
        OMB_IBMMQ_ENABLED: "false"
      omb_secrets:
        RABBITMQ_PASSWORD: omb-secret
      omb_config: |
        omb:
          routes:
            - id: rhel-route
              source: {type: rabbitmq, queue: rhel.in}
              target: {type: rabbitmq, queue: rhel.out}
              transform: "\$simple{body.toUpperCase()}"
EOF

step "T-180 The role installs and starts the bridge with its database"
playbook > "$WORK/run1.log" || { tail -40 "$WORK/run1.log"; fail "first playbook run failed"; }
if [ "$TARGET" = local ]; then
  # Podman is installed now; later steps use the bridge image under its local test name.
  on podman pull -q "ghcr.io/tokitaari/omb:$VERSION" >/dev/null
  on podman tag "ghcr.io/tokitaari/omb:$VERSION" "docker.io/library/omb:$VERSION"
  on podman pull -q docker.io/library/registry:3 >/dev/null
  on systemctl daemon-reload
fi
on systemctl start rabbitmq.service
eventually 120 rabbit http://127.0.0.1:15672/api/overview -o /dev/null || fail "test broker did not start"
on systemctl is-active omb-postgres.service omb.service >/dev/null || fail "services not active"
[ "$(on podman inspect --format '{{.State.Health.Status}}' omb)" = healthy ] || fail "bridge not healthy"
eventually 60 on curl -sf http://127.0.0.1:8081/actuator/health/readiness || fail "readiness not UP"
pass "T-180 omb-postgres.service and omb.service active, bridge healthy and ready"

if on test -f /etc/redhat-release; then
  step "T-200 On RHEL (rebuild): dnf and firewalld"
  grep -A1 "Install Podman 5 or later with Quadlet" "$WORK/run1.log" | grep -Eq "^(ok|changed): \[$HOST\]" || fail "dnf task did not run"
  on rpm -q podman container-selinux >/dev/null || fail "podman or container-selinux missing"
  [ "$(on firewall-cmd --state 2>/dev/null)" = running ] || fail "firewalld not running"
  for scope in "" --permanent; do
    on firewall-cmd $scope --list-ports | grep -qw 8080/tcp || fail "8080/tcp not open in firewalld ($scope)"
    on firewall-cmd $scope --list-ports | grep -qw 8081/tcp && fail "management port 8081 opened in firewalld ($scope)"
  done
  pass "T-200 $(on cat /etc/redhat-release): dnf found podman and container-selinux, firewalld opened 8080/tcp (runtime and permanent), not 8081"
fi

step "T-181 A second run changes nothing"
playbook > "$WORK/run2.log" || { tail -40 "$WORK/run2.log"; fail "second playbook run failed"; }
grep -Eq "$HOST +: ok=[0-9]+ +changed=0 " "$WORK/run2.log" || { grep -A3 "PLAY RECAP" "$WORK/run2.log"; fail "second run changed something"; }
pass "T-181 second run: changed=0"

step "T-182 Messages flow through the bridge"
for q in rhel.in rhel.out; do rabbit -X PUT "http://127.0.0.1:15672/api/queues/%2F/$q" -d '{"durable":true}' >/dev/null || true; done
rabbit -X POST "http://127.0.0.1:15672/api/exchanges/%2F/amq.default/publish" \
  -d '{"properties":{"delivery_mode":2,"message_id":"rhel-1","content_type":"text/plain"},"routing_key":"rhel.in","payload":"hello from quadlet","payload_encoding":"string"}' >/dev/null
eventually 60 queue_has_messages rhel.out || fail "message did not reach rhel.out"
payload=$(rabbit -X POST "http://127.0.0.1:15672/api/queues/%2F/rhel.out/get" -d '{"count":1,"ackmode":"ack_requeue_true","encoding":"auto"}' \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["payload"])')
[ "$payload" = "HELLO FROM QUADLET" ] || fail "unexpected payload $payload"
[ "$(on podman exec omb-postgres psql -U omb -d omb -tAc "select count(*) from camel_messageprocessed where messageid = 'rhel-1'")" = 1 ] \
  || fail "message id not stored in the database container"
pass "T-182 rhel.in -> rhel.out upper-cased, id stored in omb-postgres"

step "T-183 The bridge container is locked down and holds no passwords"
inspect() { on podman inspect --format "$1" omb; }
[ "$(on podman top omb huser | awk 'NR==2 {print $1}')" = 65532 ] || fail "bridge does not run as 65532"
[ "$(inspect '{{.HostConfig.ReadonlyRootfs}}')" = true ] || fail "root filesystem not read-only"
[ "$(inspect '{{.EffectiveCaps}}')" = "[]" ] || fail "capabilities left: $(inspect '{{.EffectiveCaps}}')"
inspect '{{json .HostConfig.SecurityOpt}}' | grep -q no-new-privileges || fail "no-new-privileges missing"
inspect '{{json .HostConfig.PortBindings}}' | grep -q '"HostIp":"127.0.0.1","HostPort":"8081"' || fail "management port not local only"
for secret in db-secret-e2e omb-secret; do
  on sh -c "grep -rq '$secret' /etc/containers/systemd/omb* /etc/systemd/system/omb* /etc/omb" && fail "password $secret in a unit or config file"
  inspect '{{json .Config.Env}}' | grep -q "$secret" && fail "password $secret visible in podman inspect"
done
on podman exec omb java -version >/dev/null 2>&1 || fail "java missing"
on podman exec omb sh -c true >/dev/null 2>&1 && fail "image has a shell"
pass "T-183 user 65532, read-only, no capabilities, no new privileges, management port on 127.0.0.1, no passwords in units, files or inspect, no shell"

step "T-184 Restart keeps the data; the daily dump writes a backup"
on systemctl restart omb.service
on systemctl is-active omb.service >/dev/null || fail "bridge not active after restart"
rabbit -X POST "http://127.0.0.1:15672/api/exchanges/%2F/amq.default/publish" \
  -d '{"properties":{"delivery_mode":2,"message_id":"rhel-1","content_type":"text/plain"},"routing_key":"rhel.in","payload":"duplicate","payload_encoding":"string"}' >/dev/null
sleep 10
[ "$(queue_messages rhel.out)" = 1 ] || fail "duplicate rhel-1 was delivered after the restart"
on systemctl start omb-postgres-backup.service
on sh -c 'ls /var/lib/omb/backup/omb-*.dump' >/dev/null || fail "no dump written"
on systemctl is-enabled omb-postgres-backup.timer podman-auto-update.timer >/dev/null || fail "timers not enabled"
[ "$(on podman inspect --format '{{index .Config.Labels "io.containers.autoupdate"}}' omb)" = registry ] \
  || fail "omb container not under auto-update"
pass "T-184 duplicate dropped after restart, dump in /var/lib/omb/backup, backup and auto-update timers enabled, bridge labelled for auto-update"

step "T-185 A failing health check restarts the bridge"
before=$(on systemctl show omb.service -p NRestarts --value)
# Stop the JVM with SIGSTOP (podman pause also stops the health checks). The HTTP request of the
# probe gets no answer and times out.
on kill -STOP "$(on podman inspect --format '{{.State.Pid}}' omb)"
eventually 240 restarted_since "$before" || fail "not restarted"
eventually 240 bridge_healthy || fail "not healthy again"
pass "T-185 frozen bridge was killed by its health check and restarted by systemd (restarts $before -> $(on systemctl show omb.service -p NRestarts --value))"

step "T-186 podman auto-update rolls back an image that does not become healthy"
# A local registry stands in for ghcr.io: the bridge runs from it, then a broken image is pushed
# under the same tag. Broken = the JVM only prints its version and exits, so it never gets healthy.
on sh -c 'printf "[[registry]]\nlocation = \"localhost:5000\"\ninsecure = true\n" > /etc/containers/registries.conf.d/50-e2e.conf'
on sh -c 'printf "[Container]\nImage=docker.io/library/registry:3\nContainerName=registry\nPublishPort=127.0.0.1:5000:5000\n" > /etc/containers/systemd/registry.container'
on systemctl daemon-reload
on systemctl start registry.service
eventually 30 on curl -sf http://127.0.0.1:5000/v2/ || fail "registry did not start"
on podman tag "docker.io/library/omb:$VERSION" localhost:5000/omb:rhel-e2e
on podman push -q localhost:5000/omb:rhel-e2e
playbook -e omb_image=localhost:5000/omb -e omb_version=rhel-e2e > "$WORK/run3.log" \
  || { tail -40 "$WORK/run3.log"; fail "playbook run with the local registry failed"; }
eventually 240 bridge_healthy || fail "bridge from the local registry not healthy"
good=$(on podman inspect --format '{{.Image}}' omb)
if [ "$TARGET" = local ]; then
  printf 'FROM docker.io/library/omb:%s\nENTRYPOINT ["java", "-version"]\n' "$VERSION" > "$WORK/Containerfile"
  on podman build -q --pull=never -t docker.io/omb-e2e/broken:latest -f "$WORK/Containerfile" "$WORK" >/dev/null
else
  printf 'FROM omb:%s\nENTRYPOINT ["java", "-version"]\n' "$VERSION" | docker build -q -t omb-e2e/broken - >/dev/null
  docker save omb-e2e/broken | on podman load -q >/dev/null
fi
on podman tag docker.io/omb-e2e/broken:latest localhost:5000/omb:rhel-e2e
on podman push -q localhost:5000/omb:rhel-e2e
on podman auto-update --format '{{.Unit}} {{.Updated}}' > "$WORK/auto-update.log" 2>&1 || true
grep -q "omb.service rolled back" "$WORK/auto-update.log" || { cat "$WORK/auto-update.log"; fail "no rollback reported"; }
[ "$(on podman inspect --format '{{.Image}}' omb)" = "$good" ] || fail "bridge does not run the previous image"
on systemctl is-active omb.service >/dev/null || fail "bridge not active after the rollback"
pass "T-186 broken image pushed, podman auto-update reported 'rolled back', bridge active on the previous image"

if [ "$TARGET" = local ] && command -v getenforce >/dev/null; then
  step "T-203 SELinux enforcing: containers confined, files labelled, no denials"
  [ "$(getenforce)" = Enforcing ] || fail "SELinux is $(getenforce), not Enforcing"
  for container in omb omb-postgres; do
    label=$(podman inspect --format '{{.ProcessLabel}}' "$container")
    case $label in *:container_t:*) ;; *) fail "$container runs as '$label', not container_t" ;; esac
    ps -eZ | grep -q "container_t:.*$(podman inspect --format '{{.State.Pid}}' "$container")" \
      || fail "process of $container not confined as container_t"
  done
  volume=$(podman volume inspect --format '{{.Mountpoint}}' omb-postgres)
  ls -dZ "$volume" | grep -q container_file_t || fail "volume omb-postgres not labelled container_file_t: $(ls -dZ "$volume")"
  # The configuration folder is mounted with ":Z", so Podman relabels it for the bridge only.
  config_dir=$(podman inspect --format '{{range .Mounts}}{{if eq .Destination "/config"}}{{.Source}}{{end}}{{end}}' omb)
  ls -dZ "$config_dir" | grep -q container_file_t || fail "$config_dir not labelled container_file_t: $(ls -dZ "$config_dir")"
  # shellcheck disable=SC2086 # $STARTED is two words on purpose.
  denials=$(ausearch -m AVC,USER_AVC,SELINUX_ERR -ts $STARTED -i 2>/dev/null || true)
  [ -z "$denials" ] || { echo "$denials" | tail -20; fail "SELinux denials since the test started"; }
  pass "T-203 $(cat /etc/redhat-release), SELinux Enforcing: omb and omb-postgres run as container_t, the database volume and $config_dir are container_file_t, no AVC denials during the run"
fi

if [ "$TARGET" = local ] && [ "$CIS_SCAN" != 0 ]; then
  step "T-205 CIS Level 2 Server: the role breaks no rule that passed before"
  cis_scan after --report cis-results/after.html
  python3 e2e/rhel/cis-compare.py cis-results/before.xml cis-results/after.xml || fail "the role breaks CIS rules (report: cis-results/after.html)"
  pass "T-205 CIS Level 2 Server ($CIS_PROFILE): no rule broken by the role (report: cis-results/after.html)"
fi

echo
echo "All $PASSED end-to-end checks passed."
