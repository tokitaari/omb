# Ansible collection tokitaari.omb

Deploys Open Message Bridge on Red Hat Enterprise Linux 9 with Podman Quadlet, where the bridge runs
as the same hardened image as on Kubernetes (`ghcr.io/tokitaari/omb`), managed by systemd, and on
Kubernetes or OpenShift with its Helm chart.

| Role | What it does |
|---|---|
| `omb_rhel` | Installs Podman, writes the configuration and Quadlet units, stores passwords as Podman secrets, starts the bridge and, if wanted, a PostgreSQL container with a daily dump |
| `omb_kubernetes` | Installs or upgrades the Helm chart from `oci://ghcr.io/tokitaari/charts/omb`, keeps passwords in a Secret, waits for the bridge and rolls back a release that does not get ready |

Both roles read the same variables (`omb_version`, `omb_config`, `omb_secrets`, `omb_database_*`),
so one inventory can describe a bridge on RHEL and on Kubernetes.

The collection's version is the bridge's version: collection 0.2.1 deploys image 0.2.1 by default.

## Why Podman Quadlet

- Same image, same tests as on Kubernetes; no second packaging (RPM) to build, sign and patch.
- systemd starts, stops and restarts the container (`omb.service`), logs go to the journal
  (`journalctl -u omb`).
- systemd reports the service as started only once the bridge is healthy (`Notify=healthy`). A
  failing health check kills the container and systemd starts a new one.
- `podman-auto-update.timer` pulls a moved tag daily and rolls back to the previous image when the
  new container does not become healthy. Pin `omb_version` to an exact release and move it
  yourself if you prefer controlled updates (`omb_auto_update: false`).
- The container keeps the restrictions of the Kubernetes deployment: user 65532, read-only root
  filesystem, no capabilities, no new privileges. The configuration directory is mounted read-only
  with an SELinux label of its own (`:Z`); `container-selinux` keeps SELinux enforcing.
- Passwords never land in unit files, the configuration file or `podman inspect`: they are Podman
  secrets, passed to the container as environment variables.

## Requirements

- RHEL 9.5 or later (Podman 5; RHEL 9.6 ships Podman 5.4) or a rebuild such as AlmaLinux or Rocky
  Linux 9, with access to the RHEL AppStream repository and to the registry of the image (or a
  mirror; set `omb_image`).
- Ansible 2.16 or later on the control node with the collections `containers.podman` and
  `ansible.posix`.
- The bridge runs as a rootful Podman container (systemd system service). Rootless Quadlet works
  too but needs lingering users and higher ports; it is not covered by the role.
- FIPS: the image's Java runtime is Eclipse Temurin, which is not FIPS 140-3 validated. Hosts in FIPS
  mode run it, but the bridge's cryptography is then not FIPS-validated.

## Installation

```sh
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.2.1'
```

Or build the collection from a checkout: `ansible-galaxy collection build deploy/ansible`.

## Example

`inventory.yml`:

```yaml
omb:
  hosts:
    bridge01.example.com:
      omb_version: "0.2.1"
      omb_database: container
      omb_database_password: "{{ vault_omb_db_password }}"
      omb_environment:
        RABBITMQ_HOST: rabbitmq.example.com
        IBMMQ_CONN_NAME: mq01.example.com(1414)
        IBMMQ_QUEUE_MANAGER: QM1
      omb_secrets:
        RABBITMQ_PASSWORD: "{{ vault_rabbitmq_password }}"
        IBMMQ_PASSWORD: "{{ vault_ibmmq_password }}"
      omb_config: |
        omb:
          routes:
            - id: orders
              source: {type: rabbitmq, queue: orders.in}
              target: {type: ibmmq, queue: ORDERS.OUT}
```

Run it:

```sh
ansible-playbook -i inventory.yml deploy/ansible/playbooks/rhel.yml --ask-vault-pass
```

The playbook is idempotent: a second run changes nothing. A changed configuration, secret or
version restarts the bridge.

## Variables

All variables, with their defaults and explanations, are in
[roles/omb_rhel/defaults/main.yml](roles/omb_rhel/defaults/main.yml). The most important:

| Variable | Default | Meaning |
|---|---|---|
| `omb_image`, `omb_version` | `ghcr.io/tokitaari/omb`, collection version | Image of the bridge |
| `omb_config` | no routes | Bridge configuration, written to `/etc/omb/application.yml`; reference passwords as `${NAME}` |
| `omb_environment` | `{}` | Non-secret environment variables (`RABBITMQ_HOST`, `IBMMQ_CONN_NAME`, ...) |
| `omb_secrets` | `{}` | Passwords as Podman secrets, passed as environment variables of the same name |
| `omb_database` | `external` | `external` (`omb_database_url`, `omb_database_user`) or `container` |
| `omb_database_password` | required | Password of the database user |
| `omb_tls_files` | `[]` | Certificates and keys copied to `/etc/omb/tls`, visible as `/config/tls/...` |
| `omb_management_address` | `127.0.0.1` | Address of the management port (health, Prometheus metrics); `0.0.0.0` for a remote Prometheus |
| `omb_auto_update` | `true` | Daily `podman auto-update` with rollback |
| `omb_firewall` | `true` | Open the ports in firewalld if it runs |
| `omb_audit_rules` | `true` | Write audit rules (CIS) for the setuid programs in `omb_audit_privileged_commands` (default `/usr/bin/fusermount3`, from Podman's `fuse3`) to `/etc/audit/rules.d/omb-privileged.rules`, if the host has that folder |

## Database

- `external` (default and recommended for production): the customer's PostgreSQL, ideally highly
  available and backed up by its owners.
- `container`: PostgreSQL 18 as a second Quadlet container (`omb-postgres.service`) on the same host,
  reachable only from the bridge's network, data in the Podman volume `omb-postgres`. The timer
  `omb-postgres-backup.timer` writes a `pg_dump` to `/var/lib/omb/backup` daily at 02:00 and deletes
  dumps older than 7 days (`omb_postgres_backup_days`). Copy that directory off the host with your
  backup tool. Restore: `podman exec -i omb-postgres pg_restore -U omb -d omb --clean < <dump>`.

## Operation

```sh
systemctl status omb.service
journalctl -u omb -f
podman healthcheck run omb
podman auto-update --dry-run
curl -s http://127.0.0.1:8081/actuator/health
```

## Kubernetes: role omb_kubernetes

Runs on the control node (or in an AWX / Ansible Automation Platform execution environment), which
needs `helm`, the collection `kubernetes.core` and the Python package `kubernetes`, and access to
the cluster (kubeconfig). Ansible Runner itself is not needed; see
[docs/kubernetes-deployment.md](../../docs/kubernetes-deployment.md), which also compares the role
with GitOps.

```yaml
# vars, e.g. group_vars/all.yml (passwords from Ansible Vault)
omb_version: "0.3.7"
omb_kubernetes_namespace: omb
omb_database_url: jdbc:postgresql://postgres.example.com:5432/omb
omb_database_password: "{{ vault_omb_db_password }}"
omb_secrets:
  RABBITMQ_PASSWORD: "{{ vault_rabbitmq_password }}"
  IBMMQ_PASSWORD: "{{ vault_ibmmq_password }}"
omb_config: |
  omb:
    routes:
      - id: orders
        source: {type: rabbitmq, queue: orders.in}
        target: {type: ibmmq, queue: ORDERS.OUT}
omb_helm_values:
  rabbitmq: {host: rabbitmq.messaging.svc}
  ibmmq: {connName: mq01.example.com(1414), queueManager: QM1}
  networkPolicy: {enabled: true}
```

```sh
ansible-playbook -i inventory.yml deploy/ansible/playbooks/kubernetes.yml --ask-vault-pass
```

- The role creates the namespace and the Secret `<release>-credentials` from `omb_secrets` plus
  `OMB_DB_PASSWORD`. Keys the chart does not read by itself become `secrets.extraEnv`. A checksum of
  the Secret is a pod annotation, so a changed password restarts the bridge.
- `omb_config` becomes the chart's `config`, `omb_database: cloudnativepg` switches on the built-in
  database (`postgresql.enabled`), and `omb_helm_values` holds any other chart value. It overrides
  what the role derives.
- The release waits until the bridge is ready (`omb_kubernetes_wait_timeout`, default 10 minutes)
  and is rolled back to the previous revision when it does not get ready; the playbook then fails.
- `omb_kubernetes_state: absent` uninstalls the release and removes the Secret; the namespace stays.
- Other variables: `omb_chart` (a mirror of the chart), `omb_kubernetes_release`,
  `omb_kubernetes_kubeconfig`, `omb_kubernetes_context`. All of them are in
  [roles/omb_kubernetes/defaults/main.yml](roles/omb_kubernetes/defaults/main.yml).
- Install the Helm plugin `helm-diff` on the control node for a more precise change detection.

## Tests

- `python3 -m unittest discover -s deploy/ansible/tests`: renders the Quadlet units (T-179) and
  the Helm values of `omb_kubernetes` (T-192) and runs `ansible-lint` with the production profile.
- `e2e/rhel-quadlet-e2e.sh`: applies the role to a systemd container with Podman and checks
  installation, idempotence, message flow, lockdown, backup, restart on a failing health check and
  the auto-update rollback (T-180 to T-186). With `HOST_IMAGE=omb-e2e/rocky9` (built from
  `e2e/rhel/Dockerfile.rocky9`) the target host is Rocky Linux 9 and the test also checks the dnf and
  firewalld tasks (T-200). For SELinux in enforcing mode, you must use a RHEL 9, Rocky Linux 9 or
  AlmaLinux 9 VM. In the VM, `sudo TARGET=local e2e/rhel-quadlet-e2e.sh` does the same checks on
  the VM. It also makes sure that the containers are confined and that SELinux denied nothing
  (T-203). On a VM with OpenSCAP, it also makes sure that the role breaks no rule of the CIS Level 2
  Server profile (T-205). The kickstart file `e2e/rhel/rocky9-cis-l2.ks` installs such a VM, and
  after `python3.12 -m pip install ansible`, `sudo e2e/rhel-vm-test.sh` starts the test there with
  one command (T-206).
  Refer to [docs/testing/rhel-vm.md](../../docs/testing/rhel-vm.md).
- `e2e/kind-e2e-ansible.sh`: publishes the chart to a local OCI registry and runs `omb_kubernetes`
  against a kind cluster: installation, idempotence, message flow, restart on a changed credential,
  rollback of a release that does not get ready, uninstall (T-193 to T-198).
