# Ansible collection tokitaari.omb

Deploys Open Message Bridge on Red Hat Enterprise Linux 9 with Podman Quadlet: the bridge runs as
the same hardened image as on Kubernetes (`ghcr.io/tokitaari/omb`), managed by systemd.

| Role | What it does |
|---|---|
| `omb_rhel` | Installs Podman, writes the configuration and Quadlet units, stores passwords as Podman secrets, starts the bridge and, if wanted, a PostgreSQL container with a daily dump |

The collection's version is the bridge's version: collection 0.2.0 deploys image 0.2.0 by default.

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
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.2.0'
```

Or build the collection from a checkout: `ansible-galaxy collection build deploy/ansible`.

## Example

`inventory.yml`:

```yaml
omb:
  hosts:
    bridge01.example.com:
      omb_version: "0.2.0"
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

## Tests

- `python3 -m unittest discover -s deploy/ansible/tests`: renders the Quadlet units and runs
  `ansible-lint` with the production profile (T-179).
- `e2e/rhel-quadlet-e2e.sh`: applies the role to a systemd container with Podman and checks
  installation, idempotence, message flow, lockdown, backup, restart on a failing health check and
  the auto-update rollback (T-180 to T-186). SELinux, dnf and firewalld are RHEL-specific and are
  checked on a RHEL 9 host by hand.
