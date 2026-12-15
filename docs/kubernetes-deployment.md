# Deploying Open Message Bridge on Kubernetes

Every release publishes the Helm chart twice: attached to the
[GitHub release](https://github.com/tokitaari/omb/releases) as `omb-<version>.tgz`, and as an OCI
artifact `oci://ghcr.io/tokitaari/charts/omb`, signed with Sigstore cosign by the release workflow
(keyless, like the image). The chart's default image is `ghcr.io/tokitaari/omb:<version>`. The
chart's values are described in `deploy/helm/omb/values.yaml` and in the README.

There are three ways to roll it out. They install the same chart, so you can switch between them later.

| Way | When |
|---|---|
| GitOps with Argo CD (or Flux) | Recommended for production: the desired state is in Git, every change is reviewed, drift is corrected |
| Ansible role `tokitaari.omb.omb_kubernetes` | Where deployments already run from Ansible, AWX or Ansible Automation Platform, or together with the RHEL hosts |
| `helm upgrade --install` | Tests and one-off installations |

## Passwords

Passwords never go into Git or Helm values. The bridge reads them from one Secret
(`secrets.existingSecret`), with the keys `RABBITMQ_PASSWORD`, `IBMMQ_PASSWORD`, `OMB_DB_PASSWORD`,
`OIDC_CLIENT_SECRET` and those listed in `secrets.extraEnv`. Where it comes from depends on the way:

- GitOps: from your secret store, for example External Secrets Operator (HashiCorp Vault, Azure Key
  Vault, AWS Secrets Manager, ...) or Sealed Secrets.
- Ansible: the role creates it from `omb_secrets` (kept in Ansible Vault).
- Helm: `kubectl create secret generic omb-credentials --from-literal=...`.

The pod reads the Secret at start: after you change a password, restart it
(`kubectl rollout restart deploy/omb`). The Ansible role does that by itself.

## Verify the chart before you use it

```sh
cosign verify ghcr.io/tokitaari/charts/omb:0.3.5 \
  --certificate-identity-regexp '^https://github.com/tokitaari/omb/\.github/workflows/release\.yml@' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

The same command with `ghcr.io/tokitaari/omb:0.3.5` verifies the image. In a pipeline that
promotes a version (for example the pull request that raises `targetRevision`), run both before
the merge. Flux can check the chart's signature on every sync (`OCIRepository` with
`spec.verify.provider: cosign`); for the image, admission controllers such as Kyverno or the Sigstore
policy-controller can require the signature in the cluster.

## GitOps with Argo CD

Examples in [deploy/gitops/argocd](../deploy/gitops/argocd):

1. `application.yaml`: the bridge as an Argo CD `Application` from the chart, with
   `targetRevision` set to the version and the chart values under `helm.valuesObject` (route
   configuration included).
2. `repository.yaml`: the chart repository `ghcr.io/tokitaari/charts` with OCI enabled. The
   package is public, so Argo CD needs it only to know that the URL is an OCI Helm repository.
3. `root-application.yaml`: the Application that watches your GitOps repository ("app of apps").
   Set `repoURL` and `path` to your repository and the folder that holds the first two files.

Steps:

1. Create the namespace `omb` and the Secret `omb-credentials` from your secret store before the
   first sync. It needs `OMB_DB_PASSWORD` and the password of every default connection that is
   enabled: `RABBITMQ_PASSWORD` unless `rabbitmq.enabled: false`, `IBMMQ_PASSWORD` unless
   `ibmmq.enabled: false`. Without it the pod stays in `CreateContainerConfigError`.
2. Commit `application.yaml` and `repository.yaml` to the folder of your GitOps repository.
3. Apply `root-application.yaml` once: `kubectl apply -n argocd -f root-application.yaml`. Argo CD
   then applies the other two files and installs the bridge; the Application `omb` shows
   `Synced` and `Healthy` once the bridge is ready.

Every change is a commit: Argo CD syncs it automatically (`automated` with `selfHeal`) and undoes
changes made by hand in the cluster. Argo CD checks Git every 3 minutes by default; a webhook from
your Git server makes it sync right after the push. Changed values (for example the route
configuration or `branding`) replace the pod, because the Deployment carries a checksum of the
ConfigMap. The chart uses the `Recreate` strategy, so the old pod stops before the new one starts,
and only one bridge consumes the queues at a time.

### Update and roll back

To update, raise `targetRevision` in a pull request. To roll back, lower it again, or revert the
commit; Argo CD installs the older chart with its image the same way. `ghcr.io/tokitaari/charts`
holds the chart from 0.3.0 on; older versions are only attached to their GitHub releases. If
`targetRevision` names a version that does not exist, Argo CD reports a `ComparisonError`
("not found"), changes nothing in the cluster and the running bridge keeps working.

Argo CD's own "History and Rollback" button works only while automated sync is switched off,
because automated sync would bring back the state in Git right away. With GitOps, roll back in Git.

Argo CD does not check the cosign signature of the chart. Verify it in the pipeline that changes
`targetRevision` (see [Verify the chart before you use it](#verify-the-chart-before-you-use-it)), or
require signed images in the cluster with an admission controller.

The configuration can also live in the database (`configSource: database`); then the web UI edits
the routes, and Git only holds the deployment.

## Ansible role omb_kubernetes

The role installs or upgrades the chart from the OCI registry with `kubernetes.core.helm` on the
control node. It creates the namespace and the Secret `<release>-credentials` from `omb_secrets`,
waits until the bridge is ready, and rolls back to the previous revision when it does not get
ready. Whenever a credential changes, the role restarts the pod. It uses the same variable names
(`omb_version`, `omb_config`, `omb_secrets`, `omb_database_*`) as the RHEL role, so one inventory
can drive both. Details and variables: [deploy/ansible/README.md](../deploy/ansible/README.md).

```sh
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.3.5'
ansible-playbook -i inventory.yml deploy/ansible/playbooks/kubernetes.yml --ask-vault-pass
```

### Do I need Ansible Runner?

No. Ansible Runner is the library that AWX and Ansible Automation Platform use to run playbooks in
execution environments; you do not need to install or call it yourself. Run the playbook with
`ansible-playbook`, or add the collection to a project in AWX or Ansible Automation Platform, which
use Ansible Runner internally. The execution environment needs `helm`, the collection
`kubernetes.core` and the Python package `kubernetes`.

## Helm directly

```sh
kubectl create namespace omb
kubectl -n omb create secret generic omb-credentials \
  --from-literal=RABBITMQ_PASSWORD=... --from-literal=IBMMQ_PASSWORD=... --from-literal=OMB_DB_PASSWORD=...
helm upgrade --install omb oci://ghcr.io/tokitaari/charts/omb --version 0.3.5 -n omb \
  --set secrets.existingSecret=omb-credentials -f my-values.yaml --wait
```

## Tests

- `python3 -m unittest discover -s deploy/ansible/tests`: the role's Helm values and tasks (T-192).
- `python3 -m unittest discover -s deploy/helm/omb/tests`: includes the Argo CD examples (T-199, T-201).
- `e2e/kind-e2e-ansible.sh`: publishes the chart to a local OCI registry with `dev/publish-chart.sh`
  and runs the role against a kind cluster (T-193 to T-198).
