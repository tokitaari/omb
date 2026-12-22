#!/usr/bin/env bash
# Starts a Rocky Linux 9 container in place of the test VM of the network fault test. Use it for a
# short run without a VM (see docs/testing/network-fault-test.md). The container runs systemd and
# Podman. The role omb_rhel installs the bridge in it with dev/netfault/omb-vm-vars.yml. The
# brokers stay in Docker on this machine.
#
# A container is not a VM: SELinux is not enforcing. The netem faults (delay, loss, rate) work only
# when the kernel of the Docker host has the module sch_netem. Cut, reject and flap work.
#
# Prerequisites: docker, ansible-playbook with the collections containers.podman, ansible.posix and
# community.docker, the images omb-e2e/rocky9-netfault (see dev/netfault/Dockerfile.rocky9),
# ghcr.io/tokitaari/omb:<version> and the PostgreSQL image of the role defaults.
# With --start-only, the script starts the container and loads the images of all given versions.
# It does not install the bridge. The test lab installer then installs it with the profile
# dev/testlab/profiles/container.yml (see docs/testing/testlab.md).
# Usage: dev/netfault/container-vm.sh [--start-only] [<omb version> ...]   (default: the version in pom.xml)
# Then: python3 dev/loadtest/loadtest.py ... --fault-cmd "docker exec omb-vm" --bridge-url http://<address>:8081
set -euo pipefail
cd "$(dirname "$0")/../.."

START_ONLY=0
if [ "${1:-}" = "--start-only" ]; then
  START_ONLY=1
  shift
fi
[ $# -gt 0 ] || set -- "$(dev/release.sh version)"
VERSION=$1
HOST=omb-vm
IMAGE=${HOST_IMAGE:-omb-e2e/rocky9-netfault}
PG_IMAGE=$(sed -n 's/^omb_postgres_image: //p' deploy/ansible/roles/omb_rhel/defaults/main.yml)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
on() { docker exec -i "$HOST" "$@"; }

docker rm -f "$HOST" >/dev/null 2>&1 || true
docker run -d --name "$HOST" --hostname "$HOST" --privileged --cgroupns=host -v /sys/fs/cgroup:/sys/fs/cgroup:rw \
  --tmpfs /run --tmpfs /run/lock "$IMAGE" >/dev/null
for _ in $(seq 30); do on systemctl is-system-running >/dev/null 2>&1 && break; sleep 2; done
# The address of this machine as the container sees it (the gateway of the Docker network).
BROKER_HOST=$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.Gateway}}{{end}}' "$HOST")
ADDRESS=$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$HOST")

for version in "$@"; do
  docker save "ghcr.io/tokitaari/omb:$version" | on podman load -q >/dev/null
done
# The role refers to the PostgreSQL image by digest. The container gets the local copy under its tag.
docker image inspect "${PG_IMAGE%@*}" >/dev/null 2>&1 || docker tag "$PG_IMAGE" "${PG_IMAGE%@*}"
docker save "${PG_IMAGE%@*}" | on podman load -q >/dev/null
pg_id=$(on podman image inspect --format '{{.Id}}' "${PG_IMAGE%@*}")
if [ "$START_ONLY" = 1 ]; then
  echo "container $HOST ready: address $ADDRESS, broker host $BROKER_HOST"
  echo "profile values: bridge.address $ADDRESS, brokers.address $BROKER_HOST, ansible-vars omb_postgres_image $pg_id"
  exit 0
fi
docker cp dev/netfault/omb-netfault.sh "$HOST:/usr/local/sbin/omb-netfault"
on sh -c "echo 'OMB_NETFAULT_HOST=$BROKER_HOST' > /etc/omb-netfault.conf"

mkdir -p "$WORK/collections/ansible_collections/tokitaari"
ln -s "$PWD/deploy/ansible" "$WORK/collections/ansible_collections/tokitaari/omb"
cat > "$WORK/inventory.yml" <<EOF
omb:
  hosts:
    $HOST:
      ansible_connection: community.docker.docker
      ansible_python_interpreter: /usr/bin/python3
EOF
ANSIBLE_COLLECTIONS_PATH="$WORK/collections" ANSIBLE_NOCOLOR=1 ansible-playbook -i "$WORK/inventory.yml" \
  deploy/ansible/playbooks/rhel.yml -e @dev/netfault/omb-vm-vars.yml -e "omb_netfault_broker_host=$BROKER_HOST" \
  -e "omb_version=$VERSION" -e "omb_postgres_image=$pg_id" > "$WORK/playbook.log" \
  || { tail -40 "$WORK/playbook.log"; exit 1; }
for _ in $(seq 90); do
  curl -sf "http://$ADDRESS:8081/actuator/health/readiness" >/dev/null && break
  sleep 2
done
curl -sf "http://$ADDRESS:8081/actuator/health/readiness" >/dev/null || { on journalctl -u omb.service -n 40 --no-pager; exit 1; }
echo "bridge ready in $HOST: management http://$ADDRESS:8081, broker host $BROKER_HOST"
echo "fault command: docker exec $HOST"
