# Ansible collection tokitaari.omb

This collection installs Open Message Bridge on two types of target:

- Red Hat Enterprise Linux 8, 9 or 10, or Ubuntu 26.04 LTS, with Podman and systemd. The bridge runs as the same hardened image as on
  Kubernetes (`ghcr.io/tokitaari/omb`). systemd controls it.
- Kubernetes or OpenShift, with the Helm chart of the bridge.

For a comparison of all installation methods, refer to the
[installation guide](../../docs/installation-guide.md).

| Role | What it does |
|---|---|
| `omb_rhel` | Installs Podman, writes the configuration and the systemd units, stores passwords as Podman secrets, starts the bridge and, optionally, a PostgreSQL container with a daily dump |
| `omb_kubernetes` | Installs or updates the Helm chart from `oci://ghcr.io/tokitaari/charts/omb`, keeps passwords in a Secret, waits for the bridge and rolls back a release that does not become ready |

The two roles read the same variables (`omb_version`, `omb_config`, `omb_secrets`,
`omb_database_*`). Thus one inventory can describe a bridge on RHEL and on Kubernetes.

The version of the collection is the version of the bridge. By default, collection 0.7.0 installs
image 0.7.0.

## Why Podman Quadlet

- The same image and the same tests as on Kubernetes. There is no second package (RPM) to build,
  sign and patch.
- systemd starts, stops and restarts the container (`omb.service`). The logs go to the journal
  (`journalctl -u omb`).
- systemd shows the service as started only when the bridge is healthy (`Notify=healthy`). If a
  health check fails, systemd stops the container and starts a new one.
- `podman-auto-update.timer` pulls a moved tag each day. If the new container does not become
  healthy, it rolls back to the previous image. For controlled updates, set `omb_version` to an
  exact release, change it yourself, and set `omb_auto_update: false`.
- The container keeps the limits of the Kubernetes deployment: user 65532, read-only root file
  system, no capabilities, no new privileges. The configuration directory is mounted read-only
  with its own SELinux label (`:Z`). `container-selinux` keeps SELinux in enforcing mode.
- Passwords are never in unit files, in the configuration file or in `podman inspect`. They are
  Podman secrets, which the container gets as environment variables.

### Version 8 of RHEL

RHEL 8.10 has Podman 4.9 and uses cgroups v1. Quadlet needs cgroups v2. Thus on version 8, the role
writes normal systemd services to `/etc/systemd/system`. They start the container with `podman run`.

- The names of the services, the limits, the health checks and the passwords are the same.
- A service is also started only when its container is healthy. The automatic update and its way back
  use this.
- You do not change the cgroups of the host, and you do not restart it.

Before an in-place upgrade of the host to version 9, remove the bridge with
`omb-install uninstall`. After the upgrade, install it again. The database stays.

## Requirements

- RHEL 9.5 or later (Podman 5; RHEL 9.6 has Podman 5.4), RHEL 10, or a rebuild such as AlmaLinux
  or Rocky Linux. Podman 6 needs cgroups v2, the default of RHEL 9 and 10. The host needs access to the RHEL AppStream repository and to the registry of the image
  (or a mirror; set `omb_image`).
- Or RHEL 8.10 or a rebuild, with Podman 4.9 from the default stream of the module
  `container-tools`. The control node needs Ansible 2.16 for it, because later versions do not
  support the Python 3.6 of version 8.
- Or Ubuntu 26.04 LTS (Podman 5.7), with access to the Ubuntu archive. Ubuntu 24.04 has only
  Podman 4.9, and the role supports that version only on RHEL 8.
- Ansible 2.16 or later on the control node, with the collections `containers.podman` and
  `ansible.posix`.
- The bridge runs as a rootful Podman container (systemd system service). Rootless Quadlet also
  operates, but it needs lingering users and higher ports. The role does not support it.
- FIPS: the Java runtime of the image is Eclipse Temurin, which is not FIPS 140-3 validated. Hosts
  in FIPS mode can run it, but the cryptography of the bridge is then not FIPS-validated.

## Installation

For one host, the installer `omb-install` runs this role for you (refer to the
[installation guide](../../docs/installation-guide.md#install-on-linux-with-the-installer)).

```sh
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.7.0'
```

You can also build the collection from a clone: `ansible-galaxy collection build deploy/ansible`.

## Example

`inventory.yml`:

```yaml
omb:
  hosts:
    bridge01.example.com:
      omb_version: "0.7.0"
      omb_database: container
      omb_database_password: "{{ vault_omb_db_password }}"
      omb_environment:
        RABBITMQ_HOST: rabbitmq.example.com
        IBMMQ_CONN_NAME: mq01.example.com(1414)
        IBMMQ_QMGR: QM1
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

Run the playbook:

```sh
ansible-playbook -i inventory.yml deploy/ansible/playbooks/rhel.yml --ask-vault-pass
```

The playbook is idempotent: a second run changes nothing. A changed configuration, secret or
version restarts the bridge.

If you do not have RabbitMQ or IBM MQ at the time of the installation, add
`OMB_RABBITMQ_ENABLED: "false"` or `OMB_IBMMQ_ENABLED: "false"` to `omb_environment`. To add them
later, refer to the
[administration guide](../../docs/administration-guide.md#turn-on-the-default-connection-on-rhel).

## Variables

[roles/omb_rhel/defaults/main.yml](roles/omb_rhel/defaults/main.yml) has all variables, with
their defaults and explanations. The most important variables:

| Variable | Default | Meaning |
|---|---|---|
| `omb_image`, `omb_version` | `ghcr.io/tokitaari/omb`, collection version | Image of the bridge |
| `omb_install_packages` | `true` | Install `podman` and `container-selinux` with dnf, or `podman` and `aardvark-dns` with apt. Set it to `false` when the packages are installed and the host has no package source |
| `omb_config` | no routes | Bridge configuration, written to `/etc/omb/application.yml`; reference passwords as `${NAME}` |
| `omb_environment` | `{}` | Environment variables that are not secret (`RABBITMQ_HOST`, `IBMMQ_CONN_NAME`, ...). For example, `OMB_MESSAGEHISTORY_RETENTION: 365d` keeps the message history for one year |
| `omb_secrets` | `{}` | Passwords as Podman secrets, passed as environment variables of the same name |
| `omb_database` | `external` | `external` (`omb_database_url`, `omb_database_user`) or `container` |
| `omb_database_password` | necessary | Password of the database user |
| `omb_tls_files` | `[]` | Certificates and keys, also for SFTP connections, copied to `/etc/omb/tls`, visible as `/config/tls/...` |
| `omb_web_certificate`, `omb_web_certificate_key` | empty | HTTPS for the web UI and the API: the certificate (first the certificate of the host, then the intermediate certificates) and its key without a password, both as PEM text. With both, `omb_http_port` is an HTTPS port and there is no HTTP port. Keep the key in Ansible Vault. The role stores it as a Podman secret |
| `omb_branding_files` | `[]` | Branding of the web UI: `branding.yml` with the `omb.branding` settings and the files that it names, copied to `/etc/omb/branding`. The role sets `assets-dir`. An empty list removes the branding |
| `omb_management_address` | `127.0.0.1` | Address of the management port (health, Prometheus metrics); `0.0.0.0` for a remote Prometheus |
| `omb_auto_update` | `true` | Daily `podman auto-update` with rollback |
| `omb_restart` | `false` | Restart the bridge also when the run changes nothing, for example after a run that stopped too early |
| `omb_firewall` | `true` | Open the ports in firewalld or ufw, if one of them is active. With an active ufw, the role always adds the rules for DNS and for outgoing connections of the containers |
| `omb_audit_rules` | `true` | Write audit rules (CIS) for the setuid programs in `omb_audit_privileged_commands` (default `/usr/bin/fusermount3`, from Podman's `fuse3`) to `/etc/audit/rules.d/omb-privileged.rules`, if the host has that folder |

## Database

- `external` (default, recommended for production): the PostgreSQL of the customer. Its owners
  make it highly available and make the backups.
- `container`: PostgreSQL 18 as a second container (`omb-postgres.service`) on the same
  host. Only the network of the bridge can connect to it. The data is in the Podman volume
  `omb-postgres`.

Backup and restore of the `container` database:

- Each day at 02:00, the timer `omb-postgres-backup.timer` writes a `pg_dump` to
  `/var/lib/omb/backup`. It deletes dumps that are older than 7 days (`omb_postgres_backup_days`).
- Copy that directory to a different system with your backup tool.
- The installer `omb-install` also writes `before-update-*.dump` before each update. The timer does
  not delete these files.
- To restore, use `podman exec -i omb-postgres pg_restore -U omb -d omb --clean < <dump>`.

## Operation

```sh
systemctl status omb.service
journalctl -u omb -f
podman healthcheck run omb
podman auto-update --dry-run
curl -s http://127.0.0.1:8081/actuator/health
```

## Kubernetes: role omb_kubernetes

The role runs on the control node, or in an AWX / Ansible Automation Platform execution
environment. The control node needs `helm`, the collection `kubernetes.core`, the Python package
`kubernetes` and access to the cluster (kubeconfig). You do not need Ansible Runner itself. Refer
to the [installation guide](../../docs/installation-guide.md#install-on-kubernetes-with-ansible),
which also compares the role with GitOps.

```yaml
# vars, e.g. group_vars/all.yml (passwords from Ansible Vault)
omb_version: "0.7.0"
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

- The role makes the namespace and the Secret `<release>-credentials` from `omb_secrets` and
  `OMB_DB_PASSWORD`. Keys that the chart does not read itself become `secrets.extraEnv`. A checksum
  of the Secret is a pod annotation. Thus a changed password restarts the bridge.
- `omb_config` becomes the `config` of the chart. `omb_database: cloudnativepg` turns on the
  built-in database (`postgresql.enabled`). `omb_helm_values` has all other chart values. These
  values override the values that the role sets.
- The role waits until the bridge is ready (`omb_kubernetes_wait_timeout`, default 10 minutes). If
  the bridge does not become ready, the role rolls back to the previous revision, and the playbook
  fails.
- `omb_kubernetes_state: absent` uninstalls the release and removes the Secret. The namespace
  stays.
- Other variables: `omb_chart` (a mirror of the chart), `omb_kubernetes_release`,
  `omb_kubernetes_kubeconfig`, `omb_kubernetes_context`.
  [roles/omb_kubernetes/defaults/main.yml](roles/omb_kubernetes/defaults/main.yml) has all
  variables.
- For a more precise change detection, install the Helm plugin `helm-diff` on the control node.

## Tests

- `python3 -m unittest discover -s deploy/ansible/tests`: renders the units (T-179, T-332, T-380) and
  the Helm values of `omb_kubernetes` (T-192). It also runs `ansible-lint` with the production
  profile.
- `e2e/rhel-quadlet-e2e.sh`: applies the role to a systemd container with Podman. It examines the
  installation, idempotence, message flow, lockdown, backup, restart after a failed health check
  and the auto-update rollback (T-180 to T-186).
  - With `HOST_IMAGE=omb-e2e/rocky9` (built from `e2e/rhel/Dockerfile.rocky9`), the target host is
    Rocky Linux 9. The test then also examines the dnf and firewalld tasks (T-200). For version 10,
    build the image with `--build-arg BASE=rockylinux/rockylinux:10`.
  - With `HOST_IMAGE=omb-e2e/ubuntu26`, the target host is Ubuntu 26.04 with an active `ufw`. The
    header of `e2e/rhel/Dockerfile` shows how to build this image.
  - For SELinux in enforcing mode, you must use a RHEL, Rocky Linux or AlmaLinux VM. In the
    VM, `sudo TARGET=local e2e/rhel-quadlet-e2e.sh` does the same checks on the VM. It also makes
    sure that the containers are confined and that SELinux denied nothing (T-203).
  - On a VM with OpenSCAP, the test also makes sure that the role breaks no rule of the CIS Level
    2 Server profile (T-205).
  - The kickstart file `e2e/rhel/rocky9-cis-l2.ks` installs such a VM. After
    `python3.12 -m pip install ansible`, `sudo e2e/rhel-vm-test.sh` starts the test there with one
    command (T-206). Refer to [docs/testing/rhel-vm.md](../../docs/testing/rhel-vm.md).
- `e2e/kind-e2e-ansible.sh`: publishes the chart to a local OCI registry and runs `omb_kubernetes`
  against a kind cluster (T-193 to T-198). It examines the installation, idempotence, message
  flow, restart after a changed credential, rollback of a release that does not become ready, and
  uninstall.
