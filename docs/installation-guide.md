# Installation guide

This guide tells you how to install Open Message Bridge (OMB). It is for the person who installs
and updates the bridge. For the daily tasks after the installation, refer to the
[administration guide](administration-guide.md). For all configuration keys, refer to the
[configuration reference](configuration-reference.md).

## Contents

- [Select the installation method](#select-the-installation-method)
- [Prerequisites](#prerequisites)
- [Passwords](#passwords)
- [Verify the image and the chart](#verify-the-image-and-the-chart)
- [Install on Kubernetes with Helm](#install-on-kubernetes-with-helm)
- [Install on Kubernetes with Argo CD](#install-on-kubernetes-with-argo-cd)
- [Install on Kubernetes with Ansible](#install-on-kubernetes-with-ansible)
- [Built-in PostgreSQL (CloudNativePG)](#built-in-postgresql-cloudnativepg)
- [Use your own image or a mirror](#use-your-own-image-or-a-mirror)
- [Install on Kubernetes with the installer](#install-on-kubernetes-with-the-installer)
- [Install on Linux with the installer](#install-on-linux-with-the-installer)
- [Install on Red Hat Enterprise Linux (Podman Quadlet)](#install-on-red-hat-enterprise-linux-podman-quadlet)
- [Try a released image locally](#try-a-released-image-locally)
- [Examine the installation](#examine-the-installation)
- [About the image](#about-the-image)
- [Supply chain](#supply-chain)
- [Tests of the installation methods](#tests-of-the-installation-methods)

## Select the installation method

Each [release](https://github.com/tokitaari/omb/releases) publishes the same image
`ghcr.io/tokitaari/omb:<version>` and the Helm chart. The chart is available in two forms:

- Attached to the GitHub release as `omb-<version>.tgz`.
- As OCI artifact `oci://ghcr.io/tokitaari/charts/omb`, signed with Sigstore cosign by the
  release workflow (keyless, like the image).

The default image of the chart is `ghcr.io/tokitaari/omb:<version>`. The chart describes its
values in `deploy/helm/omb/values.yaml` and in the
[configuration reference](configuration-reference.md#helm-chart-values).

| Method | When to use it |
|---|---|
| GitOps with Argo CD (or Flux) | Recommended for production. Git has the necessary state, each change gets a review, and Argo CD corrects manual changes in the cluster |
| Ansible role `tokitaari.omb.omb_kubernetes` | When deployments already run from Ansible, AWX or Ansible Automation Platform, or together with the RHEL hosts |
| Installer `omb-install --kubernetes` | One bridge on Kubernetes without GitOps and without Ansible. It needs only `helm` and `kubectl` |
| `helm upgrade --install` | Tests and installations for one time |
| Installer `omb-install` | Recommended for one host with RHEL, Rocky Linux or AlmaLinux (version 8, 9 or 10) or Ubuntu 26.04 LTS, without Kubernetes, also without internet access |
| Ansible role `tokitaari.omb.omb_rhel` | Many RHEL 8, 9 or 10 or Ubuntu 26.04 hosts, or hosts that Ansible already controls |
| `docker run` | A short local test of a released image |

```mermaid
flowchart TD
    start(["Install the bridge"]) --> k8s{"Kubernetes<br/>or OpenShift?"}
    k8s -- "no" --> rhel{"RHEL 8, 9 or 10, or<br/>Ubuntu 26.04 host?"}
    rhel -- "yes, one host" --> inst["Installer omb-install"]
    rhel -- "yes, many hosts" --> quadlet["Ansible role omb_rhel<br/>(Podman Quadlet)"]
    inst -- "runs the role" --> quadlet
    rhel -- "no, only a test" --> docker["docker run"]
    k8s -- "yes" --> prod{"Production?"}
    prod -- "yes, with GitOps" --> argo["Argo CD or Flux"]
    prod -- "yes, with Ansible" --> ansk["Ansible role<br/>omb_kubernetes"]
    prod -- "yes, by hand" --> instk["Installer<br/>omb-install --kubernetes"]
    prod -- "no, a test" --> helm["helm upgrade --install"]
    argo & ansk & instk & helm --> db{"PostgreSQL?"}
    db -- "the database of the customer" --> ext["External database (default)"]
    db -- "the chart makes it" --> cnpg["Built-in PostgreSQL<br/>with CloudNativePG"]
```

The Kubernetes methods install the same chart. Thus you can change to a different method later.

## Prerequisites

- PostgreSQL. The bridge needs it for duplicate detection, route state, audit log and
  configuration versions. Use an existing database, or the
  [built-in database](#built-in-postgresql-cloudnativepg) on Kubernetes.
- The message systems that the routes use: RabbitMQ, IBM MQ, SMB shares or Azure Service Bus. All
  are optional. You can add them later (refer to the
  [administration guide](administration-guide.md#add-a-rabbitmq-or-ibm-mq-connection)).
- For Kubernetes: Helm 3 and `kubectl` with access to the cluster.
- For RHEL: refer to [deploy/ansible/README.md](../deploy/ansible/README.md#requirements).

### Default connections

The bridge has a default RabbitMQ connection and a default IBM MQ connection. Both are on by
default. If you do not have RabbitMQ or IBM MQ at the time of the installation, turn off the
default connection:

| Installation method | RabbitMQ | IBM MQ |
|---|---|---|
| Helm, Argo CD, Ansible `omb_kubernetes` | `rabbitmq.enabled: false` | `ibmmq.enabled: false` |
| Ansible `omb_rhel`, `docker run` | `OMB_RABBITMQ_ENABLED=false` | `OMB_IBMMQ_ENABLED=false` |

When a default connection is off, the bridge does not need its password.

## Passwords

Do not put passwords into Git or Helm values. The bridge reads them from one Secret
(`secrets.existingSecret`), with these keys:

- `RABBITMQ_PASSWORD` (unless `rabbitmq.enabled: false`).
- `IBMMQ_PASSWORD` (unless `ibmmq.enabled: false`).
- `OMB_DB_PASSWORD` (unless you use the built-in database).
- `OIDC_CLIENT_SECRET` (only with OIDC login).
- The keys in `secrets.extraEnv`.

The source of the Secret depends on the installation method:

- GitOps: from your secret store, for example External Secrets Operator (HashiCorp Vault, Azure Key
  Vault, AWS Secrets Manager, ...) or Sealed Secrets.
- Ansible: the role makes it from `omb_secrets` (kept in Ansible Vault).
- Helm: `kubectl create secret generic omb-credentials --from-literal=...`.

The pod reads the Secret at start. After you change a password, restart the pod
(`kubectl rollout restart deploy/omb`). The Ansible role does this automatically.

## Verify the image and the chart

The release workflow signs the released images with [Sigstore cosign](https://docs.sigstore.dev/)
without a key. The identity is the release workflow. Before you use a version, verify the
signature of the chart:

```sh
cosign verify ghcr.io/tokitaari/charts/omb:0.7.0 \
  --certificate-identity-regexp '^https://github.com/tokitaari/omb/\.github/workflows/release\.yml@' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

To verify the image, use the same command with `ghcr.io/tokitaari/omb:0.7.0`, or in general:

```sh
cosign verify ghcr.io/tokitaari/omb:<version> \
  --certificate-identity-regexp '^https://github.com/tokitaari/omb/\.github/workflows/release\.yml@' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

Use the same command with `ghcr.io/tokitaari/charts/omb:<version>` for the chart of a different
version.

In a pipeline that promotes a version, run both commands before the merge. An example is the pull
request that increases `targetRevision`. Other options:

- Flux can examine the signature of the chart at each sync (`OCIRepository` with
  `spec.verify.provider: cosign`).
- For the image, admission controllers such as Kyverno or the Sigstore policy-controller can
  require the signature in the cluster.

## Install on Kubernetes with Helm

Use this method for tests and installations for one time.

The chart makes these objects:

```mermaid
flowchart LR
    subgraph ns["Namespace omb"]
        cm["ConfigMap<br/>routes and settings"] -- "/config" --> pod
        sec["Secret omb-credentials<br/>passwords"] -- "environment" --> pod
        pod["Deployment: 1 replica<br/>omb container"]
        svc["Service<br/>8080 web, 8081 management"] --> pod
        np["NetworkPolicy<br/>(optional)"] -.-> pod
        sm["ServiceMonitor and<br/>PrometheusRule (optional)"] -.-> svc
        cluster[("CloudNativePG Cluster<br/>(optional)")]
    end
    pod --> cluster
    pod --> extdb[("External PostgreSQL")]
    pod --> brokers["IBM MQ, RabbitMQ,<br/>Service Bus, SMB"]
```


1. Make the namespace and the Secret:

```sh
kubectl create namespace omb
kubectl -n omb create secret generic omb-credentials \
  --from-literal=RABBITMQ_PASSWORD=... --from-literal=IBMMQ_PASSWORD=... --from-literal=OMB_DB_PASSWORD=...
```

2. Write your values into `my-values.yaml`: the routes under `config`, the database under
   `database`, and the default connections under `rabbitmq` and `ibmmq`.
3. Install the chart:

```sh
helm upgrade --install omb oci://ghcr.io/tokitaari/charts/omb --version 0.7.0 -n omb \
  --set secrets.existingSecret=omb-credentials -f my-values.yaml --wait
```

4. Do the steps in [Examine the installation](#examine-the-installation).

## Install on Kubernetes with Argo CD

The examples are in [deploy/gitops/argocd](../deploy/gitops/argocd):

| File | Content |
|---|---|
| `application.yaml` | The bridge as an Argo CD `Application` from the chart. `targetRevision` has the version. The chart values are under `helm.valuesObject`, also the route configuration |
| `repository.yaml` | The chart repository `ghcr.io/tokitaari/charts` with OCI on. The package is public. Thus Argo CD needs this file only to know that the URL is an OCI Helm repository |
| `root-application.yaml` | The Application that watches your GitOps repository ("app of apps"). Set `repoURL` and `path` to your repository and to the folder with the first two files |

1. Before the first sync, make the namespace `omb` and the Secret `omb-credentials` from your
   secret store. The Secret needs `OMB_DB_PASSWORD` and the password of each default connection
   that is on:
   - `RABBITMQ_PASSWORD` unless `rabbitmq.enabled: false`.
   - `IBMMQ_PASSWORD` unless `ibmmq.enabled: false`.

   Without the Secret, the pod stays in `CreateContainerConfigError`.
2. Commit `application.yaml` and `repository.yaml` to the folder of your GitOps repository.
3. Apply `root-application.yaml` one time: `kubectl apply -n argocd -f root-application.yaml`.
   Argo CD then applies the other two files and installs the bridge.
4. Make sure that the Application `omb` shows `Synced` and `Healthy`. This occurs when the bridge
   is ready.

### How Argo CD applies changes

- Each change is a commit. Argo CD syncs it automatically (`automated` with `selfHeal`). It
  removes manual changes in the cluster.
- By default, Argo CD examines Git each 3 minutes. A webhook from your Git server starts the sync
  immediately after the push.
- Changed values (for example the route configuration or `branding`) replace the pod, because the
  Deployment has a checksum of the ConfigMap.
- The chart uses the `Recreate` strategy. Thus the old pod stops before the new pod starts. Only
  one bridge reads the queues at a time.
- The configuration can also be in the database (`configSource: database`). Then you edit the
  routes in the web UI, and Git has only the deployment.

Argo CD does not examine the cosign signature of the chart. Thus verify the signature in the
pipeline that changes `targetRevision` (refer to
[Verify the image and the chart](#verify-the-image-and-the-chart)). Or require signed images in
the cluster with an admission controller.

For updates and rollbacks with Argo CD, refer to the
[administration guide](administration-guide.md#update-and-roll-back).

## Install on Kubernetes with Ansible

The role `omb_kubernetes` does these steps:

- It installs or updates the chart from the OCI registry with `kubernetes.core.helm` on the
  control node.
- It makes the namespace and the Secret `<release>-credentials` from `omb_secrets`.
- It waits until the bridge is ready. If the bridge does not become ready, it rolls back to the
  previous revision.
- When a credential changes, it restarts the pod.

The role uses the same variable names as the RHEL role (`omb_version`, `omb_config`,
`omb_secrets`, `omb_database_*`). Thus one inventory can control both. For the variables, refer to
[deploy/ansible/README.md](../deploy/ansible/README.md).

1. Install the collection:

```sh
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.7.0'
```

2. Write the variables into your inventory (example in
   [deploy/ansible/README.md](../deploy/ansible/README.md#kubernetes-role-omb_kubernetes)).
3. Run the playbook:

```sh
ansible-playbook -i inventory.yml deploy/ansible/playbooks/kubernetes.yml --ask-vault-pass
```

### Do I need Ansible Runner?

No. Ansible Runner is the library that AWX and Ansible Automation Platform use to run playbooks in
execution environments. You do not install or use it yourself. Run the playbook with
`ansible-playbook`, or add the collection to a project in AWX or Ansible Automation Platform. These
products use Ansible Runner internally. The execution environment needs `helm`, the collection
`kubernetes.core` and the Python package `kubernetes`.

## Built-in PostgreSQL (CloudNativePG)

With `postgresql.enabled: true`, the chart makes its own PostgreSQL database. It does not use an
existing database. The [CloudNativePG](https://cloudnative-pg.io) operator runs the database.

1. Install the operator one time for each Kubernetes cluster. On OpenShift, install it from
   OperatorHub. On other clusters, use this command:

```sh
helm install cnpg cloudnative-pg --repo https://cloudnative-pg.github.io/charts \
  -n cnpg-system --create-namespace
```

2. Add these values to `my-values.yaml`:

```yaml
postgresql:
  enabled: true
  instances: 3          # primary + 2 standbys, automatic failover; 1 for test systems
  storage: {size: 5Gi}  # storageClass: empty for the default
```

3. Install the chart as in [Install on Kubernetes with Helm](#install-on-kubernetes-with-helm).
   You do not need `OMB_DB_PASSWORD` in the Secret.

For all settings, refer to the
[configuration reference](configuration-reference.md#built-in-postgresql-values). For backup and
restore, refer to the [administration guide](administration-guide.md#back-up-and-restore).

## Use your own image or a mirror

To run your own build or a mirror, build and push the image. Then set `image.repository`:

```sh
mvn package -DskipTests
docker build -t <registry>/omb:"$(dev/release.sh version)" .
docker push <registry>/omb:"$(dev/release.sh version)"
helm install omb deploy/helm/omb \
  --set image.repository=<registry>/omb --set secrets.existingSecret=omb-credentials \
  -f my-values.yaml
```

To build behind a registry mirror, give the same digests, for example
`--build-arg JDK_IMAGE=mirror.gcr.io/library/eclipse-temurin:21-jdk@sha256:<digest from the Dockerfile>`.

## Install on Kubernetes with the installer

The installer `omb-install --kubernetes` runs on a computer with access to the cluster. It asks
questions, examines the cluster, shows the changes and installs the Helm chart. For hosts that
Ansible controls, use the [Ansible role](#install-on-kubernetes-with-ansible). For GitOps, use
[Argo CD](#install-on-kubernetes-with-argo-cd). Use only one of these methods for one bridge.

```mermaid
flowchart LR
    subgraph admin["Admin computer"]
        i["omb-install --kubernetes"] --> h["helm, kubectl"]
    end
    subgraph ns["Namespace omb"]
        rel["Helm release omb"]
        sec["Secret omb-credentials<br/>passwords"]
        cm["ConfigMap omb-installer<br/>answers and version"]
    end
    h --> rel & sec & cm
```

You need these items:

- Python 3.9 or later, `helm` 3.8 or later, and `kubectl` with a context for the cluster.
- The permission to make deployments, services, Secrets and ConfigMaps in the namespace.
- An existing PostgreSQL, or the [CloudNativePG operator](#built-in-postgresql-cloudnativepg) in the
  cluster.

1. Unpack `omb-installer-0.7.0.tar.gz` (refer to [Verify the archive](#verify-the-archive)).
2. Examine the cluster. This command changes nothing:

```sh
./omb-install check --kubernetes
```

3. Install the bridge and answer the questions:

```sh
./omb-install install --kubernetes
```

4. Open the web UI with the `kubectl port-forward` command that the installer shows.
5. For other users, put an ingress with TLS in front of the service.

The first lines of each command show the context. Make sure that it is the correct cluster.

| Option | Meaning |
|---|---|
| `--context` | Context of `kubectl` (default: the current context) |
| `--namespace` | Namespace of the bridge (default `omb`) |
| `--release` | Name of the Helm release (default `omb`) |
| `--wait-minutes` | Time for the start of the bridge (default 10) |

The answer file is the same as for [Linux](#install-without-questions). Use the type `external` or
`cloudnativepg` for the database. The section `[kubernetes]` has more keys:

| Key | Meaning |
|---|---|
| `image-pull-secret` | A Secret in the namespace for a registry with a login |
| `database-instances` | Number of PostgreSQL instances. Use 3 for automatic failover |
| `database-size` | Size of each database volume, for example `5Gi` |
| `storage-class` | Storage class of the volumes. Without it, the cluster selects the class |

For your own logo and colors, refer to [Use your own branding](#use-your-own-branding). The installer
keeps each file in its own ConfigMap (refer to [Limits for the files](#limits-for-the-files)).

For a cluster without internet access, copy the image to your registry with its digest. Then set
`[images] bridge` in the answer file:

```sh
skopeo copy --all docker://ghcr.io/tokitaari/omb:0.7.0 docker://registry.example.com/omb:0.7.0
```

### Update and remove the bridge on Kubernetes

| Command | What it does |
|---|---|
| `./omb-install status --kubernetes` | Shows the version, the Helm release, and if the bridge and the database are ready |
| `./omb-install update --kubernetes` | Installs the version of the archive with the current settings and passwords |
| `./omb-install uninstall --kubernetes` | Removes the release and the passwords. The database cluster, the answers and the branding stay |
| `./omb-install uninstall --kubernetes --delete-data` | Also deletes the database cluster, the answers and the branding. You must type the word `delete` |

- With CloudNativePG, `update` first writes a dump to the current folder of your computer. The
  dump contains the routes, the audit log and the IDs of delivered messages. Keep it in a safe
  location.
- The bridge operates during this dump. Thus the dump does not know the last messages before the
  update.
- If the bridge does not become ready, the installer shows the cause. Then it goes back to the last
  Helm revision and to its passwords.
- The installer refuses a Helm release that a different tool made.
- An external database and the namespace always stay.

## Install on Linux with the installer

The installer `omb-install` installs the bridge on one host with one of these systems:

- RHEL, Rocky Linux or AlmaLinux, version 8.10, version 9.5 or later, or version 10.
- Ubuntu 26.04 LTS. The installer does not support Ubuntu 24.04.

The installer asks questions, examines the host, shows the
changes and then installs the bridge. It uses the Ansible role `omb_rhel` for the installation, but you do not
install Ansible yourself or write an inventory.

Each release has these archives:

| Archive | When to use it |
|---|---|
| `omb-installer-<version>.tar.gz` | The host can download images from `ghcr.io` and Docker Hub, or from a registry mirror |
| `omb-installer-<version>-offline-amd64.tar.gz` | A host without internet access, with an x86_64 processor |
| `omb-installer-<version>-offline-arm64.tar.gz` | A host without internet access, with an aarch64 processor |

```mermaid
flowchart LR
    subgraph admin["Admin computer (optional)"]
        a1["omb-install --host"]
    end
    subgraph host["Bridge host"]
        i["omb-install"] --> c["Examine the host"] --> q["Questions or<br/>answer file"] --> r["Role omb_rhel"] --> b["omb.service<br/>omb-postgres.service"]
    end
    a1 -- "SSH: copies itself" --> i
    reg["Registry or<br/>offline archive"] -- "images" --> r
```

### Requirements of the host

- A user with `sudo`.
- A package source for `podman`, `container-selinux` and `ansible-core`, for example the AppStream
  repository, Red Hat Satellite or a local mirror. On version 8, also `podman-plugins`. On Ubuntu, the packages are `podman`,
  `aardvark-dns` and `ansible-core` from the Ubuntu archive or a mirror. The installer installs the
  missing packages. The offline archive does not contain them. For a self-signed certificate, the
  installer also needs the package `openssl`.
- 3 GB of free space in `/var/lib/containers`, and 2 GB of memory or more.
- The ports 8443 (web UI with HTTPS) or 8080 (web UI with HTTP), and 8081 (management). You can select
  other ports.

### Version 8 of RHEL, Rocky Linux and AlmaLinux

The commands of the installer are the same as on version 9. These points are different:

- Podman 4.9 is necessary. It comes from the default stream of the module `container-tools`. If the
  host uses a different stream, `omb-install check` shows an error.
- You do not install Python first. The installer starts with the Python of the system.
- The services are in `/etc/systemd/system`, not in `/etc/containers/systemd`. Their names are the
  same, for example `omb.service`.
- For an in-place upgrade of the host to version 9, run `omb-install uninstall` first. It keeps the
  database and the configuration. After the upgrade, run `omb-install install`.

### The firewall on Ubuntu

If `ufw` is active, the installer adds rules for the bridge. If `ufw` is not active, it changes
nothing. All rules have the comment `Open Message Bridge`, and `sudo ufw show added` shows them.

- The containers can use the DNS server of their Podman network and connect to other systems.
  Without these rules, the bridge cannot find its database or connect to a broker.
- Other computers can connect to the web UI. If you open the management port, they can also connect
  to it.

A published container port needs a `route` rule with the port in the container. Thus the rule
always shows port 8080, also when the web UI has a different port on the host. A usual rule such as
`ufw allow 9090/tcp` does not open the port of a container. `omb-install uninstall` removes the rules.

### Verify the archive

Do this on a computer with internet access:

```sh
sha256sum --check --ignore-missing SHA256SUMS
cosign verify-blob omb-installer-0.7.0.tar.gz --bundle omb-installer-0.7.0.tar.gz.sigstore.json \
  --certificate-identity-regexp '^https://github.com/tokitaari/omb/\.github/workflows/release\.yml@' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

The archive contains the digests of the images. Thus Podman downloads only the images of this
release, also from a mirror.

### Install on the bridge host

1. Copy the archive to the host and unpack it. A minimal RHEL system has no `tar`. Install it first
   with `sudo dnf install tar`, or [install over SSH](#install-from-an-admin-computer-over-ssh):

```sh
tar -xzf omb-installer-0.7.0.tar.gz
cd omb-installer-0.7.0
```

2. Examine the host. This command changes nothing:

```sh
sudo ./omb-install check
```

3. Install the bridge and answer the questions:

```sh
sudo ./omb-install install
```

4. Open the web UI at the address that the installer shows. Log in as the administrator that you
   selected.
5. Add the routes under *Configuration* (refer to the
   [administration guide](administration-guide.md#change-the-configuration-in-the-web-ui)).

For a new installation, the installer suggests [HTTPS only](#use-https-only). Without HTTPS, the web UI
uses HTTP. Then put a reverse proxy with TLS in front of it for production.

### Install from an admin computer over SSH

The admin computer is a Mac or a Linux computer with Python 3.9 or later and `ssh`. It does not
need Ansible.

```sh
./omb-install check --host bridge01.example.com --user admin
./omb-install install --host bridge01.example.com --user admin
```

The installer copies itself to `/var/tmp` on the host, runs there with `sudo`, and then deletes the
copy. The questions are in your terminal. The installer uses your SSH configuration and your SSH
keys.

### Install without questions

1. Copy `answers-example.ini` from the archive, and change it.
2. Put each password into a file that only you can read, and write its path into the answer file.
   Or set a variable, for example `OMB_INSTALL_RABBITMQ_PASSWORD`.
3. Run the installer:

```sh
sudo ./omb-install install --answers my-answers.ini --yes
```

Over SSH, use the same options together with `--host`. The password files stay on the admin
computer. The installer sends the passwords through the encrypted SSH connection. It does not
write them to a file on the host.

| Section | Keys |
|---|---|
| `[database]` | `type` (`external` or `container`), `url`, `user`, `password-file` |
| `[rabbitmq]` | `enabled`, `host`, `port`, `virtual-host`, `user`, `password-file` |
| `[ibmmq]` | `enabled`, `connection`, `queue-manager`, `channel`, `user`, `password-file` |
| `[web]` | `https`, `certificate`, `certificate-key`, `certificate-names` (refer to [HTTPS only](#use-https-only)), `port`, `management-port`, `management-address`, `open-firewall`, `admin-user`, `admin-password-file` |
| `[user <name>]` | `role`, `password-file`: one section for each [additional user](#add-more-users) of the web UI |
| `[branding]` | `folder`: the folder with [your own branding](#use-your-own-branding) of the web UI |
| `[images]` | `bridge`, `postgres`: image names in a registry mirror, without a tag |
| `[secrets]` | One variable for each password of a named connection, for example `OMB_SMB_NAS_PASSWORD = passwords/nas` |

A password cannot contain `${` or a line break.

### Use HTTPS only

This is for Linux. On Kubernetes, use an ingress with TLS.

With HTTPS, the bridge itself encrypts the web UI and the API. There is no HTTP port and you do not need a
reverse proxy. In the answer file, write:

```ini
[web]
https = yes
```

Without an answer file, the installer asks for HTTPS. The default port is 8443. You can also select 443.

#### Self-signed certificate

Without your own certificate, the installer makes a self-signed certificate:

- It is for the host name and the main address of the host. To add more names or addresses, use
  `certificate-names = omb.example.com, 10.1.2.3`.
- It is valid for 825 days. `status` shows the last day.
- `install` keeps the certificate. It makes a new one when fewer than 90 days remain, or when a name is
  missing. `update` always keeps the certificate.

A browser shows a warning until you import the certificate:

1. Copy `/etc/omb/tls/web.crt` from the host to your computer.
2. Compare the SHA-256 fingerprint with the fingerprint that the installer shows:

```sh
openssl x509 -in web.crt -noout -fingerprint -sha256
```

3. Import the file as a trusted certificate into your browser or your operating system.

#### Your own certificate

1. Get a certificate for the host name from your certificate authority.
2. Put the certificate and the key into two PEM files. The certificate of the host is the first in its
   file. The certificates of the intermediate authorities come after it. The key has no password.
3. Write the paths into the answer file. A relative path starts at the answer file:

```ini
[web]
https = yes
certificate = tls/omb.crt
certificate-key = tls/omb.key
```

4. Run `omb-install install --answers answers.ini`, with the path of your answer file.

- The installer stops before the first change when the key does not agree with the certificate or has a
  password. It also stops when the certificate is expired.
- One PEM file can have the certificate and the key. Then write the same path two times.
- To renew the certificate, replace the two files and run `install` again. The bridge then restarts. The
  messages wait in the message systems.
- An answer file without `certificate` changes to a self-signed certificate. In the questions, an empty
  answer keeps your certificate, and `self-signed` replaces it.
- With `--host` and an answer file, the two files are on the admin computer. The key goes through the
  encrypted SSH connection. With `--host` and questions, the files must be on the bridge host.

If you have a PKCS12 file (`.p12` or `.pfx`), make the two PEM files from it:

```sh
openssl pkcs12 -in omb.p12 -nokeys -out omb.crt
openssl pkcs12 -in omb.p12 -nocerts -nodes -out omb.key
```

#### Change an installation from HTTP to HTTPS

`update` does not change HTTP to HTTPS, and an answer file without `https` also keeps HTTP.

1. If you use OIDC, add the new redirect address to your identity provider. Example:
   `https://bridge01.example.com:8443/login/oauth2/code/sso`.
2. Run `omb-install install` and select HTTPS. The questions suggest port 8443 in the place of 8080. The
   installer closes the old port in the firewall.
3. Change the address in your scripts. They must also trust the certificate. Example:

```sh
curl --cacert web.crt -u admin https://bridge01.example.com:8443/api/config
```

#### Notes for HTTPS

- The management port (health and metrics) stays HTTP, because the health check of the container uses it.
  By default, only the host itself can connect to it (`management-address = 127.0.0.1`).
- The bridge sends the header HSTS. A browser that trusts the certificate then uses only HTTPS for this
  host name, for one year and for all ports. If the host has other pages with HTTP, give the bridge its
  own host name. This is also important before you change back to HTTP.
- The key is only in the Podman secret `omb-web.tls-key`. `uninstall` removes it, thus the next
  `install` makes a new self-signed certificate.
- The metric `omb_tls_certificate_expiry_seconds` with the label `system="web"` shows the time that
  remains.
- An installer before version 0.7.0 does not know HTTPS. Change to HTTP before you go back to such a
  version with `update --allow-older`.

### Add more users

The installer makes the first administrator. Admins can add more users in the web UI (refer to
[Manage users in the web UI](administration-guide.md#manage-users-in-the-web-ui)). To make users during the
installation, add a section for each user to the answer file. The steps are the same for Linux and Kubernetes.

1. Write the section. The role is `viewer`, `operator` or `admin` (refer to
   [Manage users and roles](administration-guide.md#manage-users-and-roles)):

```ini
[user anna]
role = operator
password-file = passwords/anna
```

2. Put the password into the file.
3. Run `omb-install install`. Without an answer file, the installer asks for the names, the roles and
   the passwords.

- The installer keeps only a hash of the password. On Linux, the hash is in a Podman secret. On
  Kubernetes, it is in the Secret of the bridge.
- `update` keeps the users.
- To change a role or a password, change the section or the file and run `install` again. This restarts the
  bridge. Without a password file, the current password stays.
- An answer file without the section removes the user. In the questions, an empty answer keeps the users,
  and `none` removes them.
- A name has letters, digits and the characters `.`, `_`, `@` and `-`. Capital and small letters are not
  different: `Anna` and `anna` are the same user.
- If the web UI already has a user with the same name, only the user of the answer file can log in. The page
  *Users* shows the other user as *not in use*.
- In place of a password file, you can set a variable. For `anna`, it is
  `OMB_INSTALL_WEB_USER_ANNA_PASSWORD`. If a password is missing, the installer shows the name of its
  variable.
- The installer writes `/etc/omb/application.yml` again in each run. If you added users to this file by
  hand, add them to the answer file before the next run.
- An installer before version 0.7.0 does not know these sections. Remove the users before you go back to
  such a version with `update --allow-older`.

### Use your own branding

The installer can set up your logo, colors and texts for the web UI. The steps are the same for Linux
and Kubernetes.

1. Copy the folder `branding-example` from the archive.
2. Put your files into the copy: logo, favicon, fonts or a style sheet.
3. Change `branding.yml` in the copy. Write each setting on its own line. The
   [configuration reference](configuration-reference.md#branding-of-the-web-ui) explains all settings.
   For more changes, use the examples in `custom.css` (refer to
   [Custom style sheet](configuration-reference.md#custom-style-sheet)).
4. Write the path of the folder into the answer file. A relative path starts at the answer file:

```ini
[branding]
folder = my-branding
```

5. Run `omb-install install`. Without an answer file, the installer asks for the folder.

![Overview with customer branding in light and dark mode](images/ui-branding.png)

*The web UI with an example branding, in light mode (top) and dark mode (bottom).*

- The installer does not use `assets-dir`, because it sets the location of the files itself.
- The installer copies only `branding.yml` and the files that it names.
- The installer stops before the first change when a file is missing or too large. The bridge
  examines the colors and texts at its start. If one of them is not correct, the output shows the
  setting.
- On Linux, correct the setting and run the same command again. On Kubernetes, the old branding also
  comes back automatically.
- `update` keeps the branding. To change it, change the folder and run `install` again.
- An answer file without a folder removes the branding. In the questions, an empty answer keeps the
  branding, and `none` removes it.
- With `--host` and an answer file, the folder is on the admin computer. With `--host` and questions,
  the folder must be on the bridge host.
- Each file has a maximum size. Refer to the next section.

#### Limits for the files

The limits are the same on Linux and Kubernetes. They are for each file:

| File | Maximum size | Formats |
|---|---|---|
| Logo, also for dark mode and the footer | 512 KB | `.svg`, `.png`, `.jpg`, `.jpeg`, `.webp` |
| Favicon | 512 KB | `.svg`, `.png`, `.ico` |
| Font, regular or bold | 1024 KB (1 MiB) | `.woff2`, `.woff` |
| Style sheet | 256 KB | `.css` |

There is no limit for the sum of the files. The bridge refuses a larger file, because large files make
the login page slow. You cannot change these limits.

On Kubernetes, the installer stores the files in ConfigMaps. Kubernetes permits a maximum of 1 MiB of
data in one ConfigMap. Thus the installer makes one ConfigMap for each file:

| ConfigMap | Content |
|---|---|
| `omb-branding` | `branding.yml` |
| `omb-branding-<10 characters>` | One logo, font or other file. The installer calculates the characters from the file name |

- The first part of the name is the name of the Helm release (`--release`, default `omb`).
- The pod shows all files together in the folder `/branding`.
- When you remove a file from `branding.yml`, the next `install` also deletes its ConfigMap.
- Version 0.5.0 kept all files in one ConfigMap, thus the sum had a limit of 1 MiB. `update` moves the
  files into the new ConfigMaps.

This command shows the ConfigMaps:

```sh
kubectl get configmaps --namespace omb --selector app.kubernetes.io/component=branding
```

If you use the Helm chart without the installer, make the ConfigMaps yourself. Refer to
[Brand the web UI](administration-guide.md#brand-the-web-ui).

If a file is too large, make it smaller:

1. Use SVG for the logos. If you have only a PNG or JPEG file, decrease its width and change it to
   WebP. The web UI shows a logo in a small size, so a width of 600 pixels is sufficient. The command
   `cwebp` is in the package `webp` (Ubuntu, Homebrew) or `libwebp-tools` (RHEL, Rocky, Alma):

```sh
cwebp -q 90 -resize 600 0 logo.png -o logo.webp
```

2. Make a WOFF2 file from each font, with only the necessary characters. This example keeps the
   characters of most European languages with Latin letters. Make sure that the license of the font
   permits this change:

```sh
python3 -m pip install 'fonttools[woff]'
pyftsubset Inter-Regular.ttf --layout-features='*' --flavor=woff2 \
  --unicodes='U+0020-007E,U+00A0-017F,U+2010-2026,U+20AC' --output-file=inter-regular.woff2
```

3. Write the new file names into `branding.yml`.
4. Examine the size. This command changes nothing:

```sh
./omb-install check --kubernetes --answers answers.ini
```

In a test, step 2 made a font of 400 KB smaller than 30 KB.

### Change the settings

Run `sudo ./omb-install install` again. The current answers are the defaults, and an empty password
keeps the current password. Do this for these tasks:

- Add a variable for the password of a new named connection. Then use it as `${OMB_SMB_NAS_PASSWORD}`
  in the web UI.
- Change to HTTPS, or renew the certificate of the web UI.
- Change the address of a message system, the port or the password of the administrator.
- Add or remove users of the web UI.

The routes, the database and its password stay. A run without a change does not restart the bridge.
The installer does not change the type of the database.

### Examine the installation with the installer

```sh
sudo ./omb-install status
```

The command shows the version, the services, the health and the last database dump. Its exit code
is 0 only when the bridge is healthy and ready.

### Update with the installer

1. Read the release notes of the new version in [CHANGELOG.md](../CHANGELOG.md).
2. With an external database, make a backup of it. The installer dumps only the database container
   on the host.
3. Copy the archive of the new version to the host and unpack it.
4. Start the update from the new folder:

```sh
sudo ./omb-install update
```

The installer keeps the settings, the passwords and the routes. It asks no questions about them.

```mermaid
flowchart TD
    dl["Get the images"] --> stop["Stop the bridge"] --> dump["Dump the database"] --> new["Install the new version"]
    new --> healthy{"Healthy?"}
    healthy -- "yes" --> ok["The new version runs"]
    healthy -- "no" --> back["Put back the old files<br/>Start the old version"]
```

- While the bridge is stopped, the messages wait in the message systems.
- If a step fails or you stop the update, the installer starts the old version again. This also
  occurs when the SSH connection ends. The exit code is then 1.
- The dump is `/var/lib/omb/backup/before-update-from-<old version>-to-<new version>-<time>.dump`.
  It has the data of the old version, thus restore it only together with the old version.
- The installer does not delete the dump. Delete it when you do not need it.
- The installer does not restore the dump. An old dump does not know the messages that the bridge
  delivered later, thus duplicates can occur.
- After a power failure during the update, run the same command again.
- The installer refuses an update to a different major version of PostgreSQL.
- The old images stay on the host. To delete all images that no container uses, run
  `sudo podman image prune --all`.

To go back to an older version after a correct update, read the
[administration guide](administration-guide.md#with-the-installer).

### Remove the bridge with the installer

```sh
sudo ./omb-install uninstall
```

The command removes the services, the containers, the images and the passwords, and closes the
ports. The data stays: the database, `/etc/omb` with the branding, and the dumps. A later `omb-install install` uses
this data again and asks for the passwords.

To delete the data also, use this command:

```sh
sudo ./omb-install uninstall --delete-data
```

It shows what it deletes and asks two times. You must type the word `delete`. You cannot undo this
command. An external database always stays. Podman, Ansible and the audit rule for Podman stay on
the host.

### Files of the installer

| Path | Content |
|---|---|
| `/etc/omb/application.yml` | Settings of the bridge. The installer writes this file again in each run |
| `/etc/omb/tls/web.crt` | The certificate of the web UI, only with HTTPS |
| `/etc/omb/branding/` | The files of your own branding |
| `/var/lib/omb-installer/` | The answers, the installed version and the files of the version before, only for `root`. No passwords |
| `/var/lib/omb/backup/` | The daily dumps of the database container, and one dump before each update |
| `/var/log/omb-installer.log` | Output of the Ansible role, only for `root`. No passwords |
| Podman secrets `omb-*` | Passwords, the key of the web UI certificate, and the password hash of the administrator |

### Notes

- For a proxy, use `sudo HTTPS_PROXY=http://proxy.example.com:3128 ./omb-install install`.
- If the installation fails, the installer shows the cause and the last log lines. Correct the
  cause and run the same command again.
- The installer turns off `podman auto-update`, because the version is exact.
- The installer refuses a host where the Ansible role installed the bridge before.
- `update` and `uninstall` also operate over SSH with `--host`. Without a terminal, add `--yes`.
  `--delete-data` always needs a terminal.

## Install on Red Hat Enterprise Linux (Podman Quadlet)

For one host, use the [installer](#install-on-linux-with-the-installer). For many hosts, use the
Ansible role directly.

On RHEL 8, 9 and 10 and Ubuntu 26.04 LTS, the bridge runs as the same image. systemd controls it through Podman Quadlet.
On version 8, normal systemd services do this. The
Ansible collection `tokitaari.omb` in [deploy/ansible](../deploy/ansible/README.md) installs it.
The role `omb_rhel` does these steps:

- It writes the configuration to `/etc/omb`.
- It stores passwords as Podman secrets.
- It starts `omb.service`. Optionally, it also starts PostgreSQL as `omb-postgres.service`, with a
  daily dump.
- It opens the ports in firewalld, or in `ufw` on Ubuntu.
- It turns on `podman auto-update`. If a new image does not become healthy, it rolls back to the
  previous image.

```mermaid
flowchart LR
    subgraph host["RHEL host"]
        net["omb-network.service<br/>Podman network omb"]
        vol["omb-postgres-volume.service<br/>Podman volume"]
        pg["omb-postgres.service<br/>(optional)"]
        omb["omb.service<br/>bridge container"]
        bk["omb-postgres-backup.timer<br/>daily dump"]
        etc["/etc/omb<br/>application.yml"]
        sec["Podman secrets<br/>passwords"]
        au["podman-auto-update.timer<br/>rollback if not healthy"]
    end
    net --> pg
    vol --> pg
    net --> omb
    pg -- "Requires and After" --> omb
    etc -- "/config, read-only" --> omb
    sec -- "environment" --> omb
    bk --> pg
    au -.-> omb
```

The role needs RHEL 9.5 or later, or RHEL 10 (Podman 5 or later). It also supports RHEL 8.10 with
Podman 4.9. Version 8 does not have the two services for the network and the volume. Podman makes them
at the start of the containers.

1. Install the collection:

```sh
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.7.0'
```

2. Write your inventory (example in [deploy/ansible/README.md](../deploy/ansible/README.md#example)).
3. Run the playbook:

```sh
ansible-playbook -i inventory.yml deploy/ansible/playbooks/rhel.yml --ask-vault-pass
```

The same collection installs on Kubernetes with the role `omb_kubernetes` (refer to
[Install on Kubernetes with Ansible](#install-on-kubernetes-with-ansible)).

## Try a released image locally

When RabbitMQ and IBM MQ are off, the image needs only PostgreSQL.

1. Go to the root folder of this repository. Then `$PWD/config/dev-local.yml` exists. It has the
   local users `ada` / `ada-pass`, `otto` / `otto-pass` and `vera` / `vera-pass`.
2. Set `OMB_VERSION` to a released version and start the containers:

```sh
OMB_VERSION=0.7.0
docker network create omb-test
docker run -d --name omb-db --network omb-test -e POSTGRES_DB=omb -e POSTGRES_USER=omb -e POSTGRES_PASSWORD=omb-secret postgres:18.7
docker run -d --name omb --network omb-test -p 8080:8080 -p 8081:8081 \
  -e OMB_DB_URL=jdbc:postgresql://omb-db:5432/omb -e OMB_DB_PASSWORD=omb-secret \
  -e OMB_RABBITMQ_ENABLED=false -e OMB_IBMMQ_ENABLED=false \
  -v "$PWD/config/dev-local.yml:/config/dev-local.yml:ro" \
  -e SPRING_CONFIG_ADDITIONALLOCATION=file:/config/dev-local.yml \
  "ghcr.io/tokitaari/omb:$OMB_VERSION"
curl -s localhost:8081/actuator/health
```

3. Open the web UI at http://localhost:8080.
4. When you are done, remove both containers with `docker rm -f omb omb-db` and the network with
   `docker network rm omb-test`.

NOTE: If the mounted file does not exist on the host, Docker makes an empty folder in its place.
The bridge then does not start, and its log shows the folder (`docker logs omb`).

## Examine the installation

1. Make sure that the health endpoint shows `UP`. On Kubernetes:

```sh
kubectl -n omb port-forward svc/omb 8081
curl -s localhost:8081/actuator/health
```

2. Open the web UI on port 8080 through your ingress (with TLS). Log in with a local user or with
   OIDC (refer to the [administration guide](administration-guide.md#manage-users-and-roles)).
3. On the overview, make sure that each connection shows UP and each route shows *Started*.
4. Send a test message through one route. Make sure that the counter *Delivered* increases.

![Overview with all connections UP and all routes started](images/ui-overview.png)

*The overview after a correct installation, with four example routes.*

## About the image

The image is hardened:

- Its Java runtime comes from Eclipse Temurin 21. `jlink` removes all modules that the bridge
  does not need. `ARG JAVA_MODULES` of the `Dockerfile` lists the modules. `ImageJavaModulesIT`
  makes the build fail when a new dependency needs a different module.
- The base is the distroless image `gcr.io/distroless/base-nossl-debian13:nonroot`. It has only
  the C library, time zones and CA certificates. It has no shell and no package manager.
- It runs as user `nonroot` (65532). It also operates with all other user ids.
- The two base images have a fixed digest.

To debug a running pod without a shell, attach a temporary container:
`kubectl debug -it <pod> --image=busybox --target=omb`.

## Supply chain

- The workflow `.github/workflows/ci.yml` scans each pull request with
  [Trivy](https://trivy.dev/): the libraries in the jar and the container image. It fails on HIGH
  and CRITICAL vulnerabilities that have a correction. The release workflow does the same scans
  before it publishes an item. All actions of both workflows have a fixed commit.
- Each build makes a CycloneDX software bill of materials (SBOM). The SBOM is in the jar. The
  actuator serves it at `/actuator/sbom/application` on port `management`, when the `sbom`
  endpoint is exposed. Each GitHub release has it attached as `omb-<version>.cdx.json`, included
  in `SHA256SUMS`. The image has an SBOM and a provenance attestation.
- Released images and the Helm chart `oci://ghcr.io/tokitaari/charts/omb` are signed (refer to
  [Verify the image and the chart](#verify-the-image-and-the-chart)).
- Dependabot (`.github/dependabot.yml`) opens pull requests each week for Maven dependencies,
  GitHub Actions and the container base image.
- The repository has these settings on under Settings > Code security:
  - "Dependabot alerts": GitHub shows an alert when a dependency has a known vulnerability.
  - "Dependabot security updates": Dependabot opens a pull request that corrects a vulnerable
    dependency. It does not wait for the weekly run.
  - CodeQL analysis with the "Default setup": CodeQL is the code scanner of GitHub. It examines
    the source code for vulnerabilities and frequent errors, for example injection or an unsafe
    file path. The default setup uses the default query suite. It runs for each pull request, for
    each push to `main` and one time each week. It scans the Java, JavaScript, Python and GitHub
    Actions code. The results are under Security > Code scanning.
- The base image in the `Dockerfile` has a fixed digest. Dependabot updates the digest.

For the release process, refer to [releasing.md](releasing.md).

## Tests of the installation methods

| Command | What it tests |
|---|---|
| `python3 -m unittest discover -s deploy/helm/omb/tests` | The Helm chart, also the Argo CD examples (T-199, T-201) |
| `e2e/kind-e2e.sh` | End-to-end test in a local [kind](https://kind.sigs.k8s.io/) cluster |
| `e2e/kind-e2e-postgresql.sh` | The built-in PostgreSQL (installs the CloudNativePG operator) |
| `python3 -m unittest discover -s deploy/ansible/tests` | The Helm values and tasks of the Ansible roles (T-192) |
| `e2e/kind-e2e-ansible.sh` | Publishes the chart to a local OCI registry with `dev/publish-chart.sh` and runs the role `omb_kubernetes` against a kind cluster (T-193 to T-198) |
| `python3 -m unittest discover -s deploy/installer/tests` | The installer and its archives (T-282 to T-290, T-292, T-317, T-333, T-334) |
| `e2e/installer-e2e.sh` | The installer on new Rocky Linux and AlmaLinux hosts, version 8, 9 and 10, and on Ubuntu 26.04: online, offline and over SSH (T-293 to T-297) |
| `e2e/rhel-quadlet-e2e.sh` | The role `omb_rhel` (refer to [deploy/ansible/README.md](../deploy/ansible/README.md#tests) and [docs/testing/rhel-vm.md](testing/rhel-vm.md)) |
