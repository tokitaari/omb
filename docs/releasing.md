# Releasing Open Message Bridge

One version number names everything that is released together:

| Where | Example |
|---|---|
| `pom.xml` `<version>` and the jar `omb-0.2.0.jar` | `0.2.0` |
| `deploy/helm/omb/Chart.yaml` `version` and `appVersion` | `0.2.0` |
| `deploy/ansible/galaxy.yml` `version` and `omb_version` in `deploy/ansible/roles/omb_rhel/defaults/main.yml` | `0.2.0` |
| Image | `ghcr.io/tokitaari/omb:0.2.0` |
| Helm chart as OCI artifact | `oci://ghcr.io/tokitaari/charts/omb`, version `0.2.0` |
| `targetRevision` in the Argo CD example `deploy/gitops/argocd/application.yaml` | `0.2.0` |
| Git tag and GitHub release | `0.2.0` (no `v` in front) |
| `CHANGELOG.md` section | `## [0.2.0] - 2026-12-14` |

The web UI footer and `/actuator/info` show the version and the git commit of the build.

## Which number

Versions follow [Semantic Versioning](https://semver.org/):

- **MAJOR** for incompatible changes to the route configuration, the Helm chart values or the
  database tables, that is, anything that makes an existing installation fail or behave
  differently after the update without changes on its side.
- **MINOR** for new features.
- **PATCH** for fixes.

Before 1.0.0 an incompatible change raises MINOR instead (0.1.0 becomes 0.2.0), and the
CHANGELOG marks it **Breaking**. Version 1.0.0 is reserved for the first production use at the
customer; from then on incompatible changes raise MAJOR.

## How a release happens

1. **The pom always holds the next release.** The first pull request after a release raises the
   version in `pom.xml`, in `Chart.yaml` (`version` and `appVersion`) and in the Ansible collection
   (`galaxy.yml` and `omb_version` of each role) and `targetRevision` of the Argo CD example by
   the rule above and
   says in its description which rule applies. Later pull requests raise it further only if they
   need a higher level (for example a feature after a fix: 0.1.1 becomes 0.2.0). There is no
   `-SNAPSHOT`.
2. **Changes collect under `[Unreleased]`** in `CHANGELOG.md`, as before.
3. **The last pull request of a unit of work cuts the release:** it moves the entries from
   `## [Unreleased]` to a new section `## [<version>] - <date>`, leaves `## [Unreleased]` empty
   and adds the link `[<version>]: https://github.com/tokitaari/omb/compare/<previous>...<version>`
   at the end (the first release links to `releases/tag/0.1.0`), and changes the
   `[Unreleased]` link to `compare/<version>...HEAD`.
4. **Merging that pull request is the release.** The workflow `.github/workflows/release.yml`
   sees a CHANGELOG section for the pom version without a git tag, runs all tests and then
   publishes:
   - the image `ghcr.io/tokitaari/omb:<version>` for linux/amd64 and linux/arm64,
   - the Helm chart as OCI artifact `oci://ghcr.io/tokitaari/charts/omb` version `<version>`
     (pushed with `dev/publish-chart.sh`, which tries a failed push up to 5 times because ghcr.io
     sometimes cannot tag a manifest it has just received), signed with cosign like the image,
   - the GitHub release `<version>`, which creates the tag on the merge commit, with the
     CHANGELOG section as its text and `omb-<version>.jar`, the Helm chart `omb-<version>.tgz`,
     the software bill of materials `omb-<version>.cdx.json` (CycloneDX) and `SHA256SUMS` attached.

   Before it publishes anything, the workflow scans the jar and the image with Trivy and stops on
   HIGH or CRITICAL vulnerabilities that have a fix. The image carries an SBOM and provenance
   attestation and is signed with Sigstore cosign without a key; `cosign verify` with the identity
   of `release.yml` checks it (see the README, "Supply chain").

   Merges whose version has no CHANGELOG section yet, or is already tagged, release nothing.

   The first release that pushes the chart creates the package `charts/omb` on ghcr.io as private.
   Make it public once under the package's settings (Danger Zone > Change visibility), as was done
   for the image.

## Checks

`dev/release.sh` runs on Linux and with the bash 3.2 of macOS:

```sh
dev/release.sh version
dev/release.sh check
dev/release.sh pr-check
dev/release.sh plan
dev/release.sh notes 0.1.0
```

- `version` prints the version in `pom.xml`.
- `check` fails when `pom.xml` is not `MAJOR.MINOR.PATCH`, when `Chart.yaml` or the Ansible
  collection (`galaxy.yml`, `omb_version`) differs from it, when
  the version skips a number after the last release (after 0.1.0 only 0.1.1, 0.2.0 or 1.0.0),
  when the CHANGELOG has a newer release, when entries are left under `[Unreleased]` of a cut
  version, or when a link at the end is missing.
- `pr-check` also fails when the version is already tagged: raise it first.
- `plan` prints `release` or `none` for the release workflow.
- `notes` prints the CHANGELOG section of a version.

The workflow `.github/workflows/ci.yml` runs `pr-check`, `mvn verify` and the Helm chart tests on
every pull request. `ReleaseScriptTest` (T-139 to T-142) tests the script.

## If a release fails

Nothing is tagged until the last step, so fix the cause in a pull request and merge it, or start
the *Release* workflow again by hand (*Actions > Release > Run workflow*). If only the image was
pushed, the next run pushes it again under the same tag.

The image package is created by the first release. If it is not public, set it once to public
under *Packages > omb > Package settings > Change visibility*, so clusters can pull it without a
token.
