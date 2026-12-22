# Releasing Open Message Bridge

One version number identifies all parts of a release:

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

The footer of the web UI and `/actuator/info` show the version and the git commit of the build.

## Which number

The versions follow [Semantic Versioning](https://semver.org/):

- **MAJOR** for incompatible changes to the route configuration, the Helm chart values or the
  database tables. An incompatible change makes an installation fail or operate differently
  after the update, if the installation does not change its configuration.
- **MINOR** for new features.
- **PATCH** for corrections.

Before 1.0.0, an incompatible change increases MINOR (0.1.0 becomes 0.2.0). The CHANGELOG marks
the change as **Breaking**. Version 1.0.0 is for the first production use at the customer. After
1.0.0, incompatible changes increase MAJOR.

## How to make a release

```mermaid
flowchart LR
    pr1["First PR after a release:<br/>increase the version"] --> prs["Each PR: entry under<br/>[Unreleased]"]
    prs --> cut["Last PR: cut<br/>[version] - date"]
    cut -- "merge to main" --> wf["release.yml:<br/>section for the pom version<br/>and no tag?"]
    wf -- "no" --> none(["No release"])
    wf -- "yes" --> tests["All tests,<br/>Trivy scan"]
    tests --> img["Image amd64 + arm64,<br/>signed, SBOM"]
    tests --> chart["Helm chart OCI,<br/>signed"]
    img & chart --> rel["GitHub release and tag:<br/>jar, chart, SBOM, SHA256SUMS"]
```

1. **The pom always has the next release.** The first pull request after a release increases
   the version by the rules above. It changes these files:
   - `pom.xml`.
   - `Chart.yaml` (`version` and `appVersion`).
   - The Ansible collection: `galaxy.yml` and `omb_version` of each role.
   - `targetRevision` of the Argo CD example.

   The description of the pull request tells which rule applies. Later pull requests increase
   the version again only if they need a higher level. For example, a feature after a correction
   changes 0.1.1 to 0.2.0. There is no `-SNAPSHOT`.
2. **Each pull request adds its changes under `[Unreleased]`** in `CHANGELOG.md`.
3. **The last pull request of a unit of work cuts the release.** It does these changes in
   `CHANGELOG.md`:
   - It moves the entries from `## [Unreleased]` to a new section `## [<version>] - <date>`.
     `## [Unreleased]` stays empty.
   - It adds the link `[<version>]: https://github.com/tokitaari/omb/compare/<previous>...<version>`
     at the end. The first release links to `releases/tag/0.1.0`.
   - It changes the `[Unreleased]` link to `compare/<version>...HEAD`.
4. **The merge of that pull request is the release.** The workflow `.github/workflows/release.yml`
   finds a CHANGELOG section for the pom version without a git tag. It runs all tests and then
   publishes these items:
   - The image `ghcr.io/tokitaari/omb:<version>` for linux/amd64 and linux/arm64.
   - The Helm chart as OCI artifact `oci://ghcr.io/tokitaari/charts/omb` version `<version>`,
     signed with cosign like the image. `dev/publish-chart.sh` pushes the chart. If a push fails,
     the script tries it again, a maximum of 5 times. The reason: sometimes ghcr.io cannot tag a
     manifest that it received a short time before.
   - The GitHub release `<version>`. It makes the tag on the merge commit. Its text is the
     CHANGELOG section. These files are attached: `omb-<version>.jar`, the Helm chart
     `omb-<version>.tgz`, the software bill of materials `omb-<version>.cdx.json` (CycloneDX), the
     installer archives and `SHA256SUMS`.
   - The installer archives `omb-installer-<version>.tar.gz` and
     `omb-installer-<version>-offline-<amd64 or arm64>.tar.gz`, each with a cosign signature
     (`.sigstore.json`). `dev/build-installer.py` builds them with the digest of the pushed image.
     It takes two Ansible collections from the package `ansible` on PyPI, with a fixed SHA-256.

   Before the workflow publishes an item, it scans the jar and the image with Trivy. It stops if
   it finds HIGH or CRITICAL vulnerabilities that have a correction. The image has an SBOM and a
   provenance attestation. It is signed with Sigstore cosign without a key. `cosign verify` with
   the identity of `release.yml` examines the signature (refer to the
   [installation guide](installation-guide.md#verify-the-image-and-the-chart)).

   A merge does not make a release if its version has no CHANGELOG section, or if its version
   has a tag.

   The first release that pushes the chart makes the package `charts/omb` on ghcr.io as private.
   Make the package public one time in its settings (Danger Zone > Change visibility). The image
   package got the same change.

## Checks

`dev/release.sh` runs on Linux and with the bash 3.2 of macOS:

```sh
dev/release.sh version
dev/release.sh check
dev/release.sh pr-check
dev/release.sh plan
dev/release.sh notes 0.1.0
```

- `version` shows the version in `pom.xml`.
- `check` fails in these conditions:
  - `pom.xml` is not `MAJOR.MINOR.PATCH`.
  - `Chart.yaml` or the Ansible collection (`galaxy.yml`, `omb_version`) has a different version.
  - The version skips a number after the last release. After 0.1.0, only 0.1.1, 0.2.0 or 1.0.0
    are correct.
  - The CHANGELOG has a newer release.
  - There are entries under `[Unreleased]` of a cut version.
  - A link at the end is missing.
- `pr-check` also fails when the version has a tag. Increase the version first.
- `plan` shows `release` or `none` for the release workflow.
- `notes` shows the CHANGELOG section of a version.

The workflow `.github/workflows/ci.yml` runs `pr-check`, `mvn verify` and the Helm chart tests
for each pull request. `ReleaseScriptTest` (T-139 to T-142) tests the script.

## If a release fails

The workflow makes the tag only in the last step. Thus you can correct the cause in a pull
request and merge it. Or start the *Release* workflow again manually (*Actions > Release > Run
workflow*). If the workflow pushed only the image, the next run pushes it again with the same tag.

The first release makes the image package. If the package is not public, change it to public one
time (*Packages > omb > Package settings > Change visibility*). Then clusters can pull the image
without a token.

## Update the release notes of released versions

The release workflow writes the release notes one time, when it creates the release. If you
change the CHANGELOG text of a released version later, the release page keeps the old text. To
put the current text on the release pages:

1. Merge the CHANGELOG change to `main`.
2. Open *Actions > Release notes > Run workflow*.
3. Optional: in *Versions*, type the versions to update, separated by spaces. Leave it empty to
   update all released versions.
4. Optional: select *Show the changes and change no page* to see the changes first.
5. Click *Run workflow*.

The workflow runs `dev/update-release-notes.sh`. The script replaces the notes part of each page
with the current CHANGELOG section. It keeps the *Installation* block that the release workflow
added. A page that already has the current text does not change. The files, the tag and the
image of a release do not change. `UpdateReleaseNotesScriptTest` (T-226) tests the script.

