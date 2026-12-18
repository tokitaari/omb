# Changelog

All notable changes to Open Message Bridge.
Format: [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), versions follow
[Semantic Versioning](https://semver.org/) - MAJOR: incompatible changes to the route
configuration, the Helm chart values or the database tables, MINOR: new features, PATCH: fixes.
Before 1.0.0, which marks the first production use, incompatible changes raise MINOR and are
marked **Breaking**.

The version in `pom.xml` is always the next release; the release workflow uses the section of a
version as the text of its GitHub release, and the jar, the Helm chart, the image and the git tag
carry the same version (see `docs/releasing.md`). Entries name the pull request that made the
change.

## [Unreleased]

### Added
- `done-retention` for SMB sources (#61). With it, a job deletes moved files that are older than
  the retention from `.done`, by default every hour (`omb.done-retention.interval`). Each deletion
  is written to the audit log and counted in `omb_done_files_expired_total`. The configuration
  editor has the field "Delete moved files after". Without `done-retention`, the bridge keeps all
  moved files, as before.

### Changed
- An SMB source moves a delivered file to `.done/<yyyy-MM-dd>` (the day of the move in the time
  zone of the bridge) instead of `.done` (#61). In the long soak test of 0.3.6, the bursts became
  slower all the time (from 42 s to 88 s in 4.3 hours), because Samba moves a file into a folder
  with many files slowly: 71 ms for each file with 26,800 files, 2 ms with an empty folder. Files
  that a bridge moved to `.done` before stay there.
- The documentation is now in Simplified Technical English (ASD-STE100) and has a new structure
  (#62). The README is short and has a list of all guides. The new installation guide has all
  installation methods. It replaces `docs/kubernetes-deployment.md`. The new administration guide
  gives procedures for the daily tasks, for example how to add a RabbitMQ or IBM MQ connection
  after the installation. The new configuration reference has all configuration keys and Helm
  values. `docs/start-dev.md`, `docs/releasing.md`, the ADRs, the load test guide and the README
  of the Ansible collection have the same style. The test `DocsStyleTest` examines the links, the
  sentence length and the approved words of the guides.

### Fixed
- The inventory example in the README of the Ansible collection used the environment variable
  `IBMMQ_QUEUE_MANAGER`, which the bridge does not read. It now uses `IBMMQ_QMGR` (#62).

## [0.3.6] - 2026-12-17

### Added
- A load, soak and failure test for the DPCU loopback setup (#58). `dev/loadtest/loadtest.py`
  sends test files through all three pairs at a set rate with bursts and checks that each message
  arrives one time, complete and in order. It records throughput, latency, backlog, memory and
  dead letters, and writes a report with graphs. A failure plan (`dev/loadtest/failures-all.txt`)
  kills, pauses and restarts RabbitMQ, IBM MQ, the Service Bus emulator, PostgreSQL, Samba and the
  bridge while the traffic runs. `dev/loadtest/apiload.py` sends web UI and configuration API
  requests with HTTP Basic and bearer tokens, applies configuration changes and resends dead
  letters at the same time. The guide is `docs/testing/load-test.md`; the test catalog has the
  results of the first runs (T-212 to T-214) and the unit tests of the checker (T-208 to T-211),
  which CI runs.

### Fixed
- An SMB source no longer stops reading new files (#58). The SMB client kept directory listings
  in memory while it held an SMB 3 directory lease, and with Samba 4.23 these listings became old:
  in the load test, a route waited 11 s for each file that it had already moved and did not see
  new files for up to 13 minutes, without a log message. The bridge now switches off directory
  leases for all SMB endpoints (bean `ombSmbConfig`), so each poll reads the directory from the
  server.
- The dead-letter page of a route with a Service Bus dead-letter queue no longer leaks memory
  (#58). Each page view made a new Service Bus client with its own AMQP connection, and these
  stayed in memory (in the load test, the heap grew by 280 MiB in 16 minutes). The store now keeps
  one receiver for listing and closes it when the configuration changes or the bridge stops.
- A Service Bus message that a route receives while it stops now goes back to Service Bus at once
  (#59). Camel held such a message without settling it, so Service Bus delivered it again only when
  its lock expired (60 s by default), and without sessions newer messages passed it. The bridge now
  uses its own variant of the Camel Service Bus component, which abandons the message. The README
  tells that a strict order on Service Bus needs sessions, because after a crash a locked message
  still waits for its lock.

## [0.3.5] - 2026-12-15

### Changed
- The test catalog records the first complete run of the VM test on a CIS Level 2 Rocky Linux 9.9
  VM with release 0.3.4: all 10 checks passed, with SELinux in enforcing mode and no CIS rule
  broken by the role (#57).

### Fixed
- The CIS Level 2 test VM passes the CIS rules that failed before the role in the 0.3.4 run
  (#57). The `%post` script of `e2e/rhel/rocky9-cis-l2.ks` masks `bluetooth.service`,
  `systemd-journal-remote.socket` and `rsyslog.service` (journald is the only logging service),
  gives the SSH host keys mode `0600` when `sshd-keygen@.service` makes them at the first boot,
  allows SSH only for the group `wheel`, and sets the date of the last password change of the
  installer user. The CIS scan of `e2e/rhel-quadlet-e2e.sh` uses the `PATH` of root
  (`/usr/sbin:/usr/bin`): with `sudo e2e/rhel-vm-test.sh`, the user's `~/.local/bin` made
  `root_path_all_dirs` and `no_dirs_unowned_by_root` fail. `e2e/rhel/cis-tailoring.xml` waives
  `ensure_root_password_configured` and `grub2_password`: the kickstart file contains no
  passwords, and each customer sets them in its own installation process.

## [0.3.4] - 2026-12-14

### Fixed
- The UTM guide `docs/testing/rhel-vm.md` adds `console=tty0` to the boot options of the
  installer (#56). Without it, the UTM window of an ARM64 VM showed only a cursor, because Linux
  sends its messages to the serial port. The guide also tells how to check the kickstart URL and
  what a `404` means. A test makes sure that the URL in the guide names the kickstart file in the
  repository.
- The kickstart file `e2e/rhel/rocky9-cis-l2.ks` adds `console=tty0` to the boot options of the
  installed system, so that the login prompt shows in the UTM window (#56).
- The kickstart file applies the CIS Level 2 Server profile in its `%post` script with
  `oscap xccdf eval --remediate` (#56). The OpenSCAP add-on of the installer stopped with "SCAP
  Security Guide not found on the system", because the installer image of Rocky Linux has no SCAP
  Security Guide.
- The VM test starts with one command, `sudo e2e/rhel-vm-test.sh` (#56). It uses the Ansible that
  the user installed with `python3.12 -m pip install ansible`, runs the end-to-end test as root
  with `TARGET=local` and `CIS_SCAN=1`, and writes `e2e-cis.log` (T-206). In the first UTM run,
  the Ansible installation with `sudo` did not operate and the test started in container mode
  without `TARGET=local`.
- Procedure 2 of `docs/testing/rhel-vm.md` checks each CIS mount with its own `findmnt` command
  (#56). `findmnt` with more than one path printed nothing.
- The RHEL role writes an audit rule for the setuid program `/usr/bin/fusermount3`, which Podman
  installs with `fuse3` (#56). Without it, the CIS rule `audit_rules_privileged_commands` failed
  after the role on the CIS Level 2 VM (T-207). The variables `omb_audit_rules` and
  `omb_audit_privileged_commands` control it.
- The CIS tailoring file waives `file_permissions_ungroupowned` (#56). The files of the container
  image layers in `/var/lib/containers/storage/overlay` keep the groups of the images, which the
  host does not have.
- The install and verify examples name version 0.3.4 (#56).

## [0.3.3] - 2026-12-13

### Added
- The end-to-end test of the RHEL role runs on a RHEL 9, Rocky Linux 9 or AlmaLinux 9 VM with
  `TARGET=local` (#55). It applies the role to the VM and uses the published images. It also
  checks SELinux in enforcing mode: the containers run as `container_t`, the database volume and
  `/etc/omb` have the label `container_file_t`, and the audit log has no SELinux denials (T-203).
- The kickstart file `e2e/rhel/rocky9-cis-l2.ks` installs a Rocky Linux 9 test VM with the CIS
  Level 2 Server profile, SELinux in enforcing mode, the CIS file systems and their mount options
  (#55). It contains no passwords. Its test validates it with pykickstart (T-204).
- On a VM with OpenSCAP, the end-to-end test scans the CIS Level 2 Server profile before and after
  the role (#55). It fails when the role breaks a rule that passed before (T-205). The tailoring
  file `e2e/rhel/cis-tailoring.xml` waives the rules that a Podman host must break, each with its
  reason. At this time, it waives only IPv4 forwarding, which the Podman bridge network needs.
- `docs/testing/rhel-vm.md` tells how to make the CIS Level 2 VM in UTM on a Mac and how to do the
  test (#55).

### Changed
- The install and verify examples in `README.md`, `docs/kubernetes-deployment.md` and
  `deploy/ansible/README.md` and the Argo CD example `deploy/gitops/argocd/application.yaml` name
  version 0.3.3 (#55).

## [0.3.2] - 2026-12-13

### Fixed
- The release workflow tries a failed push of the Helm chart to ghcr.io up to five times, waiting
  longer each time (#53). The first release run of 0.3.1 failed because ghcr.io could not yet tag
  the chart it had just received ("failed to perform "Tag" on destination: ... not found"), and
  only a manual re-run published the release.
- The install and verify examples in `README.md` and `docs/kubernetes-deployment.md` name
  version 0.3.2 (#54).

## [0.3.1] - 2026-12-13

### Added
- `deploy/gitops/argocd/root-application.yaml` is an Argo CD Application that watches a folder of
  your GitOps repository and applies the other examples from it ("app of apps") (#51).

### Fixed
- `docs/kubernetes-deployment.md` now gives the steps of the first Argo CD installation, the Secret
  that must exist before the first sync and which keys it needs, how to roll back (lower
  `targetRevision` or revert the commit, from chart 0.3.0 on), what happens with a version that does
  not exist, why Argo CD's rollback button needs automated sync switched off, and that Argo CD does
  not check the chart's cosign signature (#51). A live test with Argo CD 3.6 confirmed the steps:
  install, sync of a changed value, self-heal, rollback to 0.2.1 and back to 0.3.0.
- The install and verify examples in `README.md` and `docs/kubernetes-deployment.md` name
  version 0.3.1 (#52).

## [0.3.0] - 2026-12-13

### Added
- Releases publish the Helm chart as an OCI artifact `oci://ghcr.io/tokitaari/charts/omb`, signed
  with Sigstore cosign like the image (#44). The chart stays attached to the GitHub release.
- The Ansible role `omb_kubernetes` installs or upgrades the bridge on Kubernetes or OpenShift from
  that chart (#44): it keeps passwords in a Secret, restarts the bridge when one changes, waits until
  the bridge is ready and rolls back a release that does not get ready. It reads the same variables
  as the RHEL role.
- `docs/kubernetes-deployment.md` describes GitOps with Argo CD (examples in `deploy/gitops/argocd`),
  the Ansible role and plain Helm, how to keep passwords out of Git and how to verify the chart's
  signature (#44).
- The end-to-end test of the RHEL role also runs on Rocky Linux 9 (#49): `e2e/rhel/Dockerfile.rocky9`
  builds a Rocky Linux 9 test host with dnf, firewalld and Podman with `container-selinux`, and
  with `HOST_IMAGE=omb-e2e/rocky9` the test also checks the role's dnf and firewalld tasks.

### Changed
- The CI and release workflows pull nothing from Docker Hub any more (#47): Trivy comes from
  `ghcr.io/aquasecurity/trivy` with the same digest and is pulled with up to five attempts before
  the scans, and the image is built with the Temurin image of `mirror.gcr.io` and the digest that
  the `Dockerfile` pins. The release of 0.2.1 failed once because the connection to Docker Hub was
  reset while Trivy was pulled.
- The web UI uses htmx 4.0.2 instead of 2.0.11 (#48, replaces Dependabot #39). The page keeps the
  behaviour of htmx 2: error responses such as 401 after the session ended are not swapped into the
  page, requests have no time limit, the configuration form marks the target and swap that its
  buttons use as `:inherited`, and the Edit and Remove buttons of the configuration page still send
  the route or connection they belong to (htmx 4 sends the value of a clicked button only for submit
  buttons). htmx 4 has no switch for scripts in loaded content; the Content Security Policy
  (`script-src 'self'`, no inline scripts, no eval) still blocks them, as it blocks htmx expressions.
- `dev/release.sh check` requires `omb_version` of every role of the Ansible collection, not only
  of `omb_rhel`, to equal the version in `pom.xml` (#44).

## [0.2.1] - 2026-12-12

A fix for a start without users when a mounted configuration file is missing, and dependency
updates.

### Added
- The README explains how to try a released image locally with PostgreSQL only (#45).

### Fixed
- The bridge refuses to start when `spring.config.location` or `spring.config.additional-location`
  names a folder where a file is expected, and its log names the folder (#45). Spring Boot skipped
  such a folder without an error, and `docker run -v` creates an empty folder when the mounted file
  does not exist on the host: the bridge then started without the settings of that file, for
  example without any user who can log in. Locations marked `optional:` or ending in `/` are not
  checked.

### Changed
- The CI workflow downloads the jar for the vulnerability scan with `actions/download-artifact`
  8.0.2 instead of 7.0.0 (#46, from Dependabot #38).
- The TLS tests generate their certificates with Bouncy Castle `bcpkix-jdk18on` 1.87 instead of
  1.85 (#46, from Dependabot #40); test scope only, not part of the jar or the image.

## [0.2.0] - 2026-12-12

Security hardening of the bridge, its build and its deployment, an optional built-in PostgreSQL
database, a hardened distroless image, OpenShift support, deployment on RHEL 9 with Podman and the
Apache License 2.0. Read the **Breaking** entries before updating.

### Added
- The Helm chart can run its own PostgreSQL database (#35) with `postgresql.enabled: true`, managed by
  the CloudNativePG operator: one instance or a primary with standbys, synchronous replication and
  automatic failover, TLS with a verified server certificate and a generated password. Continuous
  backups to S3, Azure Blob Storage or Google Cloud Storage and restore from a backup work with the
  Barman Cloud plugin. The database is kept when the release is uninstalled. An existing database
  stays the default.
- Failed logins of local users are throttled (#32): after 5 failures a user name is locked for that
  client address, and a client address that tries 20 user names is locked for all of them, both for
  15 minutes (`omb.ui.login.*`, Helm values `ui.login.*`). A locked form login says so, HTTP Basic
  gets 429 with `Retry-After`, and each lock is audited as `login.locked`.
- The web UI sends a Content-Security-Policy that allows only the bridge's own scripts, styles,
  fonts and images (#32), plus `Referrer-Policy` and `Permissions-Policy` headers. The page scripts
  moved from inline code into `/js/omb.js`.
- Opening a dead-letter page is audited as `dead-letter.view` (#32), and
  `omb.ui.hide-dead-letter-content` (Helm value `ui.hideDeadLetterContent`) hides message content
  and refuses downloads while keeping failure details and headers.
- Every audit entry is also written as a log line of logger `omb.audit` with key-value fields
  (#32), so a log collector can forward the audit trail to a SIEM, also as JSON with Spring Boot
  structured logging.
- Connection tests in the editor and API are audited as `config.test` with the failed endpoints
  (#32).
- The overview names every RabbitMQ and IBM MQ connection that uses TLS without host name
  verification, and building such a connection logs a warning (#32).
- The session timeout of the web UI can be set with `OMB_SESSION_TIMEOUT` (Helm value
  `ui.sessionTimeout`, default 30 minutes) (#32).
- Every pull request and release scans the jar and the container image with Trivy (#36) and
  fails on HIGH and CRITICAL vulnerabilities that have a fix. All actions of the workflows are
  pinned to a commit.
- Each build makes a CycloneDX software bill of materials (#36, #41): it is inside the jar, attached to
  each GitHub release as `omb-<version>.cdx.json` (covered by `SHA256SUMS`) and attached to the
  image as an attestation. Released images are signed with Sigstore cosign (keyless, by the release
  workflow), and Dependabot proposes weekly updates for Maven dependencies, GitHub Actions and the
  base image.
- The Helm chart can add a NetworkPolicy (#36) with `networkPolicy.enabled=true`, which lets in
  only the given peers to the web UI and management ports and lets out only DNS and the broker,
  database, SMB and HTTPS ports.
- The tables can belong to a separate migration user (#36) (`database.migrationUsername`, password
  under `OMB_DB_MIGRATION_PASSWORD`), so the bridge's own user can add audit log entries but not
  change or delete them.
- The Helm chart runs on OpenShift (#37): it detects OpenShift (`openshift: auto`) and leaves out the
  fixed user, group and fsGroup ids, which the `restricted-v2` security context constraint assigns.
- The Ansible collection `tokitaari.omb` deploys the bridge on Red Hat Enterprise Linux 9 with Podman
  Quadlet (#42): its role `omb_rhel` runs the image as a systemd service with the same restrictions
  as on Kubernetes, keeps passwords in Podman secrets, can run PostgreSQL as a second container with
  a daily dump, opens firewalld and updates the image with `podman auto-update`, which rolls back
  to the previous image when a new one does not become healthy.
- The image contains a health probe without shell or curl (#42):
  `java -cp /app/BOOT-INF/classes io.github.tokitaari.omb.tools.HealthProbe` checks the liveness
  endpoint, for container health checks outside Kubernetes.
- Open Message Bridge is licensed under the Apache License 2.0 (#42): `LICENSE` and `NOTICE` are in
  the repository and in the image under `/licenses/`, the image carries the label
  `org.opencontainers.image.licenses=Apache-2.0`, and the pom, the Helm chart and the Ansible
  collection name the license. The license files of the base image and the Java runtime stay in
  the image.

### Changed
- **Breaking:** route expressions (`filter`, `transform`, `file-name`) may only use message data:
  the body, headers, dates, ids and a few string methods (#32). Expressions that read environment
  variables, system or Spring properties, call beans or use reflection are refused, because whoever
  edits routes could otherwise read every secret of the pod or run code. Database mode always
  applies the rule; file mode stops at start-up unless `omb.config.unrestricted-expressions` is set.
- **Breaking:** probes and Prometheus metrics moved to the management port 8081 (#32)
  (`OMB_MANAGEMENT_PORT`); port 8080 serves only the web UI and API. The Helm chart has the Service
  ports `http` (8080) and `management` (8081) instead of a single `management` port on 8080, so an
  ingress must now point to port `http`. Health shows its components (broker hosts, errors) only to
  admins.
- **Breaking:** local users need a bcrypt, argon2, pbkdf2 or scrypt password hash (#32); `{noop}`
  and fast hashes such as `{sha256}` stop the start.
- **Breaking:** the built-in configuration has no fallback passwords any more (#32): the database
  password must be set, unset RabbitMQ and IBM MQ passwords stay empty instead of `omb-secret`, and
  `config/dev-local.yml` holds the ones of the local compose stack.
- Behind an ingress the bridge trusts `X-Forwarded-*` headers from private addresses (#32), so the
  session cookie is `Secure` behind TLS, the OIDC redirect URI uses `https` and login locks see the
  real client address. The session cookie is `SameSite=Lax`.
- Unexpected errors of the configuration API answer with a reference to the log line instead of the
  exception text (#32).

- The bridge creates and updates its database tables with Flyway (#36) instead of running
  `schema.sql` at each start. An existing database keeps its data and only gets the tables it lacks.
- The pod no longer mounts a service account token (#36) (Helm value
  `automountServiceAccountToken`, default `false`), and the install notes warn when the chart
  creates the Secret from passwords in the values.
- The container base image is pinned by digest, and the image installs the Ubuntu security updates
  that the base image lacks (#36), such as the glibc fix for CVE-2026-136270.
- The image is hardened (#37): its Java runtime is cut down with jlink from Eclipse Temurin 21 to
  the modules the bridge needs, on the distroless base `gcr.io/distroless/base-nossl-debian13`
  without shell or package manager, and both base images are pinned by digest. It replaces the
  Ubuntu-based Temurin JRE image that PR 36 used, so the security updates installed with apt-get
  are no longer needed. A scan with Trivy finds 10 low or unrated findings in the operating system instead
  of 155, and the image is about half the size. The image runs as user `nonroot` (65532), the Helm
  chart's default user, group and fsGroup ids follow, and the image works with any other user id.
- `dev/release.sh check` also requires the Ansible collection's version and the role's
  `omb_version` to equal the version in `pom.xml` (#42).

### Fixed
- An SMB target file name taken from message data could leave the target directory with `..` or a
  leading `/` and overwrite files elsewhere on the share (#32). Such names, empty or `.` path
  parts, the bridge's temporary prefix and Windows device names are now message errors and go to
  the dead-letter endpoint.
- The Azure Service Bus client now uses proton-j 0.35.0 (#36), which fixes CVE-2026-66274 (denial
  of service through deeply nested AMQP types).

## [0.1.0] - 2026-12-11

The first release: everything built so far.

### Added
- Releases (#31): the version in `pom.xml` is always the next release and equals the Helm chart's
  `version` and `appVersion`. When a merge to `main` brings the CHANGELOG section of that version,
  the release workflow runs all tests and publishes the image `ghcr.io/tokitaari/omb:<version>`
  (linux/amd64 and linux/arm64) and a GitHub release with the tag `<version>`, this section as its
  text, and the jar, the Helm chart and their SHA-256 checksums attached. `dev/release.sh` checks
  that the versions fit together; every pull request runs it and all tests, and fails when its
  version is already released.
- The web UI footer and `/actuator/info` show the git commit next to the version (#31), so builds
  between two releases, which carry the same version, can be told apart.
- Dead letters can be downloaded from the web UI (#34) as the original bytes, under the
  original SMB file name where known; every download is written to the audit log
  (`dead-letter.download`).
- Scripts can call the API with bearer tokens from the identity provider (#33), for example
  from the client credentials flow of a Keycloak service account or an Entra ID app registration:
  `spring.security.oauth2.resourceserver.jwt.issuer-uri` with the required `audiences` (Helm values
  `api.jwt.issuerUri` and `api.jwt.audiences`). Roles come from the token like those of a web UI
  login, the audit log names the client, and refused tokens are audited without the token. HTTP
  Basic with local users can be switched off with `omb.api.basic-auth: false` (Helm value
  `api.basicAuth`).
- The default RabbitMQ and IBM MQ connections can be switched off (#28) with
  `omb.rabbitmq.enabled: false` and `omb.ibmmq.enabled: false` (Helm values `rabbitmq.enabled`
  and `ibmmq.enabled`, both `true` by default), so a bridge with only SMB shares, Service Bus or
  named connections needs no such broker and becomes ready without one. A switched-off default
  connection is never opened and not checked by readiness, the editor lists it as switched off,
  and routes that would use it are refused at start-up, on validation and in the connection test.
- Web UI roles can come from several claims and several identity-provider roles or groups each
  (#30): `omb.ui.oidc.roles-claims` (for example `[roles, groups]`) and
  `viewer-roles`, `operator-roles` and `admin-roles` (Helm values `ui.oidc.rolesClaims`,
  `viewerRoles`, `operatorRoles`, `adminRoles`), so a customer's existing directory groups, such as
  Entra ID group object ids, LDAP distinguished names or Keycloak group paths, can be used without
  new roles or attributes. A configured name without a slash also matches a Keycloak top-level group
  path, never a group of that name elsewhere in the tree. When Entra ID leaves out the groups of a
  user in too many groups, the bridge logs a warning.
- The web UI can show its own logos in dark mode (#27): `omb.branding.logo-dark` and
  `omb.branding.footer.logo-dark` (Helm values `logoDark` and `footer.logoDark`) are optional and
  work like `colors-dark`, so without them the light logos are shown in dark mode too. In mode
  `auto` the browser picks the logo that matches the system setting.
- The environment badge can have its own color in dark mode (#29):
  `omb.branding.environment.color-dark` (Helm value `environment.colorDark`) is optional, and
  without it the badge keeps `environment.color`.
- The web UI can carry a customer's branding (#26), configured under `omb.branding` (Helm value
  `branding.settings`): the product name in the navigation bar, tab titles and login page, a logo and
  favicon, the primary, navigation and background colors, a font with its own WOFF2 files, a footer
  line with up to 3 links, an optional small logo (for example of a parent group, with alt text and
  link) and the bridge version, a welcome text on the login page and an extra style
  sheet. Files come from a mounted folder (`omb.branding.assets-dir`, Helm value
  `branding.existingConfigMap`), are read once at start-up and served by the bridge itself, never
  from external sites, so the UI also works without internet access. Invalid colors, texts, links or
  files stop the start with a message that names the setting, and colors with too little contrast
  are logged as warnings.
- The web UI has a dark mode (#26), which follows the system setting by default; `omb.branding.mode`
  can fix it to `light` or `dark`, and `omb.branding.colors-dark` sets the brand colors for it.
- The web UI can show an environment badge such as PROD or TEST (#26) in the navigation bar, on the
  login page and in the browser tab title (`omb.branding.environment`), and an optional "Powered by
  Open Message Bridge" line in the footer.
- Message errors are parked at once (#25): a message whose filter or transform fails, whose body
  cannot be converted, whose SMB file name is refused, or which is too large for the target (IBM
  MQ reasons 2030 and 2031, RabbitMQ `larger than configured max size`, Service Bus message size
  exceeded) goes to the dead-letter endpoint after the first attempt, and the route goes on with the
  next message. Routes can add their own error classes with `redelivery.dead-letter-immediately-on`,
  also in the editor's route form. Dead letters carry the new header `ombDeadLetterKind`
  (`message-error` or `retries-exhausted`), and the web UI marks message errors.
- Routes can share a dead-letter queue per system (#24): when several routes name the same IBM MQ,
  RabbitMQ or Service Bus queue on the same connection, each route lists, resends, deletes and
  expires only the dead letters whose `ombDeadLetterRoute` names it. The dead-letter page names
  the other routes sharing the queue and counts the messages that belong to none of them, which
  are left in place. One dead-letter queue per route stays the recommended setup.
- The RabbitMQ and IBM MQ connection forms of the configuration editor have a TLS section (#23):
  TLS off, on, or off with the settings kept; CA file or truststore, client certificate and key or
  keystore, password references, host name verification, and for IBM MQ the cipher suite and peer
  name. The connection lists have a TLS column, also for the `default` connections.
- The connection test explains TLS failures of RabbitMQ and IBM MQ connections in plain words
  (#23): an untrusted or expired server certificate, a host name that is not in the certificate,
  a missing client certificate, a port without TLS, and the IBM MQ reasons 2393, 2397, 2398, 2399
  and a refused channel negotiation (AMQ9503).
- TLS for RabbitMQ and IBM MQ connections (#22): a named connection gets a `tls` block, the default
  connections `omb.rabbitmq.tls` and `omb.ibmmq.tls` (Helm values `rabbitmq.tls` and `ibmmq.tls`).
  The certificate authority to trust comes from a PEM file (`ca`) or a PKCS12 truststore; a client
  certificate from PEM files (`certificate`, `private-key`, also encrypted keys) or a PKCS12
  keystore switches on mutual TLS. Host names are verified unless `verify-hostname: false`; IBM MQ
  connections set the `cipher-suite` of the channel (standard Java names) and can check the queue
  manager's distinguished name with `peer-name`. Passwords of keys and stores are `${VAR}`
  references to the Secret, and in database mode the files must exist. Connections without `tls`
  stay unencrypted, so existing configurations work unchanged.
- The gauge `omb_tls_certificate_expiry_seconds` (#22) shows for each TLS connection the seconds until
  its earliest loaded CA or client certificate expires, and the chart's PrometheusRule has the
  alert `OmbTlsCertificateExpiresSoon`, which fires `metrics.prometheusRule.certificateExpiryDays`
  (default 14) days before.
- The Helm value `tls.secrets` (#22) mounts Secrets with certificates (for example from cert-manager)
  read-only into the pod.
- A local TLS setup (#22): `dev/tls/generate-certs.sh` creates a test CA with server and client
  certificates, the docker compose profile `tls` starts a RabbitMQ broker with mutual TLS (port
  5671) and an IBM MQ queue manager `QM3` with a TLS channel (port 1415), and
  `config/dev-tls.yml` has routes between them. The development guide describes it in section 9.
- Several RabbitMQ brokers and IBM MQ queue managers (#20): further connections are defined under
  `omb.rabbitmq.connections.<name>` and `omb.ibmmq.connections.<name>` and referenced by source,
  target and dead-letter endpoints with `connection: <name>`. Endpoints without a connection keep
  using the broker and queue manager of the deployment settings, now named `default`, so existing
  configurations work unchanged. Each named connection has its own connection factory and Camel
  component, set up like the default one (cached, transacted IBM MQ sessions; RabbitMQ publisher
  confirms). Passwords are references to the Kubernetes Secret such as
  `${OMB_RABBITMQ_PARTNER_PASSWORD}`; plain passwords are refused in database mode. A changed
  connection restarts only the routes that use it, and connections no route uses any more are
  closed. The configuration editor has forms for both kinds of connection and lets each endpoint
  choose one, the connection test uses the endpoint's connection, and readiness, the overview and
  `ombDeadLetterSource` name the named connections (e.g. `ibmmq:central:ORDERS.OUT`).
- A DPCU loopback test setup for the local stack: `dev/loopback-setup.sh` creates six SMB shares
  and, for three loopback pairs, an IBM MQ queue with an alias queue, a RabbitMQ fanout exchange
  bound to a queue and (in the Service Bus emulator) a topic with a subscription, each route with
  its own dead-letter queue. `config/loopback-test.yml` holds the six routes. With `--verify` the
  script sends a file through each pair and checks that it comes back; `--api` loads the routes
  into a bridge in database mode and `--dry-run` only prints what would be done.
- A development guide `docs/start-dev.md` (#16): prerequisites and ports, building and running
  single tests, starting the local stack and the bridge (also with Maven and from the IDE), the
  dev logins, test messages for every example route, the Service Bus emulator, stopping and
  resetting, and troubleshooting. Files named `*.local.yml` are ignored by git for local
  configuration.
- A local quick start (#15): `config/dev-local.yml` with the local dev users `ada`, `otto` and
  `vera`, `config/dev-oidc.yml` and a Keycloak in docker compose (profile `keycloak`, port 8180)
  whose realm has a user for each role and one without a bridge role. The README describes how to
  build, test, start and log in.
- Azure Service Bus queues as dead-letter endpoints (#14): dead letters are listed, resent, deleted
  and expired like the others, and passing messages while looking for one does not use up the queue's
  max delivery count. Dead letters from a Service Bus session keep the session id
  (`ombDeadLetterSessionId`) and return to that session when resent. Dead letters of a route whose
  source is a Service Bus topic can only be deleted, because resending would reach every subscription.
- Azure Service Bus as source and target (#13): endpoints `type: servicebus` with a `queue`, or a
  `topic` (as source with a `subscription`), and optional `sessions: true`. Namespaces are defined
  under `omb.servicebus.<name>` and sign in with a SAS connection string from the Secret or with
  Microsoft Entra ID (workload identity, managed identity). Sources use peek-lock, one message at a
  time, and complete a message only after delivery; the lock is renewed while the route retries.
  Messages sent to Service Bus carry their source id as `MessageId`, so Service Bus duplicate
  detection drops a message sent twice. The connection test, the configuration editor, the JSON
  schema and the API support Service Bus.
- Helm values `serviceAccountName` and `podLabels` (#13), for example for Azure workload identity.
- Dead-letter endpoints take `retention` (#12), e.g. `retention: 30d`: an hourly job deletes dead
  letters parked longer ago, writes each deletion to the audit log (`dead-letter.expire`) and counts
  it in `omb_dead_letters_expired_total`. Without it dead letters are kept, as before. The dead-letter
  page shows when each message expires, and the configuration editor has a field for it.
- SMB sources take `stable-for` (#11): a file is read only after it has been unchanged for this
  time (default `1s`, as before), so applications that write slowly or pause while writing to a
  shared directory are not read early. The configuration editor has a field for it.
- Configuration editor in the web UI (#10), page *Configuration* for admins. Routes and SMB
  connections are edited in forms or directly as YAML or JSON text. *Validate* shows errors or
  the changes and a coloured diff to the active version. *Test connections* checks that the
  queues, exchanges and shares exist without sending anything. *Apply* stores a new version
  with a comment. Versions can be viewed with their diff and restored, and the configuration can
  be imported from and exported to files. With `omb.config.source=file` the editor validates and
  exports but does not apply.
- `POST /api/config/test` runs the connection test for a configuration (#10).
- Route configuration from the database (#9): with `omb.config.source=database` the routes and
  SMB connections are stored as versions in PostgreSQL (table `OMB_CONFIG_VERSION`, with user,
  time, comment and diff). On the first start the routes from `omb.config.seed-file` become
  version 1. The default `omb.config.source=file` keeps the configuration in files (GitOps) and
  makes it read-only at runtime.
- Changing the configuration without a restart (#9): only added, changed and removed routes are
  stopped, rebuilt and started (messages in progress are finished first); all other routes keep
  running. If a route cannot start, the previous routes are put back and the change is refused.
  Any earlier version can be restored as a new version.
- REST API `/api/config` for admins (#9): export as YAML or JSON, validate with precise error
  paths and a diff to the active version, apply, list versions and restore. Scripts can log in
  with HTTP Basic and a local user; browser sessions need the CSRF token. Applied changes,
  restores and failed attempts are written to the audit log; successful HTTP Basic requests are
  not logged as logins, failed ones are.
- Published JSON schema of the configuration at `/api/config/schema` (#9) for editors and CI
  checks.
- Helm chart value `configSource` (`file` or `database`) (#9).
- Web UI on the bridge's HTTP port (#8). *Overview* (role `viewer`): routes with source,
  target, status and counters, and the state of the RabbitMQ, IBM MQ, database and SMB
  connections, refreshed every 5 seconds. *Stop* and *Start* per route (role `operator`); a
  stopped route stays stopped after a restart (table `OMB_ROUTE_STATE`). *Dead letters* per route
  (role `operator`) with failure details and content, each with *Resend* and *Delete*. *Audit
  log* (role `admin`) with logins, failed logins and every change (table `OMB_AUDIT_LOG`).
- Login for the web UI (#8): local users under `omb.ui.users` with password hashes, and OIDC
  (Keycloak, Microsoft Entra ID, ...) through `spring.security.oauth2.client.*`, with roles read
  from a claim (`omb.ui.oidc.roles-claim`, default `roles`). Roles include the lower ones
  (`admin` > `operator` > `viewer`). Probes and `/actuator/prometheus` stay open.
- Resending dead letters (#8) writes the message back to the route's source, where it is
  processed again behind the messages already waiting, and removes it from the dead-letter
  endpoint only after the source accepted it. New headers `ombDeadLetterId` and, for files,
  `ombDeadLetterFileName` identify the message and keep the original file name.
- Helm chart: `ui.usersSecret` (local users from a Secret) and `ui.oidc.*` (identity provider,
  client secret from the Secret) (#8).
- Health check `smb` for the configured SMB shares (#8), shown in the web UI and at
  `/actuator/health`; it does not affect readiness.
- Failure details on dead letters (#6): every message moved to a dead-letter endpoint carries
  `ombDeadLetterRoute`, `ombDeadLetterSource`, `ombDeadLetterReason`, `ombDeadLetterFailedAt` and
  `ombDeadLetterAttempts`, as RabbitMQ headers or IBM MQ message properties. On an SMB
  dead-letter directory the details are only in the log.
- Prometheus counter `omb_dead_letters_total{route}` (#6), present with 0 from start-up, and an
  optional `PrometheusRule` in the Helm chart (`metrics.prometheusRule.enabled`) whose alert
  `OmbDeadLetters` fires when a route dead-letters a message.
- Kubernetes deployment (#5): container image (`Dockerfile`, non-root, layered Spring Boot jar)
  and Helm chart `deploy/helm/omb` with exactly one replica and the `Recreate` strategy (each
  route has a single consumer to keep order, so the chart refuses `replicaCount` other than 1),
  routes from a ConfigMap, passwords from an existing or chart-created Secret, read-only root
  file system, liveness, readiness and startup probes, Prometheus scrape annotations and an
  optional ServiceMonitor.
- Health groups for the probes (#5): liveness checks only the application itself, so a broker
  outage never restarts the pod; readiness also checks RabbitMQ, IBM MQ and the database.
- Prometheus metrics at `/actuator/prometheus` with message counters per route (#5).
- End-to-end test in a local kind cluster, `e2e/kind-e2e.sh` (#5): installs the chart next to
  RabbitMQ, IBM MQ, Samba and PostgreSQL and checks delivery, a pod restart with 20 messages in
  flight and a broker outage.
- SMB shares as source and target (#4): connections under `omb.smb.<name>`. As source, each file
  becomes one message, oldest first, read only once it has not changed for one second; hidden
  files are skipped and delivered files are moved to `.done` (`after-read: move`) or deleted
  (`after-read: delete`). As target, each message becomes one file, written under a hidden
  temporary name and renamed when complete; the name comes from `file-name`, the source file or
  a unique default.
- SMB file names containing `: * ? " < > | \` or control characters are rejected (#4); the
  message is retried or parked in the dead-letter endpoint. Otherwise the SMB server stores the
  content in an alternate data stream of an empty file, and the message would be acknowledged
  while its content is effectively lost (found during development with a name such as
  `now:yyyy`). Write Camel expressions in the Spring configuration as `$simple{...}`; Spring
  resolves `${...}` itself.
- Duplicate detection (#3): each route remembers the ids of processed source messages in
  PostgreSQL (table `CAMEL_MESSAGEPROCESSED`) and skips a message it has already delivered; ids
  are deleted after `omb.idempotency.retention` (default 7 days). Messages without an id are
  never treated as duplicates.
- `message-format` for IBM MQ targets (#3): `mqstr` (default) writes plain MQSTR messages without
  JMS header for non-Java receivers, `jms` keeps the JMS RFH2 header.
- Bridge routes (#2): routes are configured under `omb.routes` with source, target, optional
  filter and transformer (Camel Simple), retries with exponential back-off (forever by default)
  and an optional dead-letter endpoint for messages that still fail after the last retry. First
  connectors: IBM MQ and RabbitMQ in both directions.
- Guaranteed delivery and ordering (#2): a source message is acknowledged only after the target
  confirmed it (RabbitMQ publisher confirms with `mandatory`, IBM MQ transacted sessions); every
  route has a single consumer.
- Test catalog `docs/testing/test-catalog.md` (#1): every automated test and manual live check
  with its purpose, steps, expected result and the results of each run.
- Project skeleton: Java 21, Spring Boot and Apache Camel (decision in
  `docs/adr/0001-technology-stack.md`), and `docker-compose.yml` with RabbitMQ, IBM MQ, Samba and
  PostgreSQL for local development.
- `CHANGELOG.md`.

### Changed
- The version no longer ends in `-SNAPSHOT` (#31), and the Helm chart's default image is
  `ghcr.io/tokitaari/omb` instead of `omb`, so the chart installs the released image of its
  version without further settings.
- The dead-letter page shows binary content, such as a PDF from an SMB share, as a hex dump of the
  first 4 KB instead of unreadable text (#34), and text only up to 64 KB, so very large messages
  no longer slow the page down.
- The Helm values `ui.oidc.viewerRole`, `operatorRole` and `adminRole` are empty by default
  (#30); the bridge still uses `omb-viewer`, `omb-operator` and `omb-admin` unless a role is
  configured, so existing installations behave as before.
- The web UI has a footer with the bridge version and a default favicon, and destructive buttons
  such as *Stop*, *Delete* and *Remove* are outlined in red, so they stay distinct from primary
  buttons also with a red brand color (#26).
- Routes with a dead-letter endpoint no longer retry message errors (#25): such a message used to
  block its route for all retries, or for good with `max-redeliveries: -1`. Routes without a
  dead-letter endpoint still retry them and log once per message that a dead-letter endpoint would
  park it.
- The DPCU loopback setup has one shared dead-letter queue, `rabbit_dlq_DPCU2`, for both routes
  of the RabbitMQ pair (#24), so shared and separate dead-letter queues are both tested; the other
  pairs keep one dead-letter queue per route.
- A configuration in which two routes park dead letters in the same SMB directory is refused
  (#24), because files carry no route and their dead letters could not be told apart.
- The RabbitMQ of docker compose creates the queues of the example routes at startup (#15), so
  `config/example-routes.yml` runs without creating them by hand.
- Route ids may only contain letters, digits, `.`, `_` and `-` and are at most 100 characters
  long (#9), so they can be used in Camel endpoint names and database columns.
- Configuration stored in the database may use `${...}` only for SMB passwords (#9), which must
  reference a variable from the Kubernetes Secret; plain-text passwords are refused. Camel
  expressions in `filter`, `transform` and `file-name` may use `${...}` as before.
- IBM MQ dead letters are always written in JMS format (#6), whatever `message-format` says,
  because IBM MQ drops message properties, and with them the failure details, from plain MQSTR
  messages.
- IBM MQ connections are cached and shared (#4) instead of opened per message; opening and
  closing many connections made the IBM MQ client fail with a `NullPointerException`.

### Fixed
- Routes that named the same dead-letter queue saw each other's dead letters (#24): the
  dead-letter page of one route listed the other's messages, a resend from there sent them to the
  wrong source, and retention deleted them by the wrong route's rules.
- `docs/start-dev.md` explains how `mvn verify` finds Docker when Testcontainers reports
  `Could not find a valid Docker environment`, as on a Mac whose `docker` uses the socket of its
  own context: export `DOCKER_HOST` from that context, or allow the default Docker socket in
  Docker Desktop.
- `dev/loopback-setup.sh` prints the commands in its hints on a line of their own and without
  quotes. Copied from the end of a sentence together with the closing quote, a command left zsh
  waiting at `quote>`.
- The commands in `README.md` and `docs/start-dev.md` can be pasted into zsh, the default shell
  on macOS: zsh passed the `# comments` after them to the command as arguments, so
  `dev/loopback-setup.sh` stopped with `unknown option: #`. The script now explains that error,
  runs itself again with bash when started with `zsh` or `sh`, and waits for the RabbitMQ
  management API, which answers a few seconds after the container is healthy.
- `dev/loopback-setup.sh` runs with the bash 3.2 of macOS: it stopped with
  `bad array subscript` because it used a negative array index and an associative array (bash 4).
- docker compose runs IBM MQ and the SQL Server of the Service Bus emulator as `linux/amd64`, so
  they start on a Mac with Apple silicon, where Docker refused them for lack of an arm64 image.
- The Service Bus integration test waits for the source message to be completed instead of
  checking at once: the bridge completes it after the exchange has finished, which can be just
  after the target has the copy, so the test failed now and then.

[Unreleased]: https://github.com/tokitaari/omb/compare/0.3.6...HEAD
[0.3.6]: https://github.com/tokitaari/omb/compare/0.3.5...0.3.6
[0.3.5]: https://github.com/tokitaari/omb/compare/0.3.4...0.3.5
[0.3.4]: https://github.com/tokitaari/omb/compare/0.3.3...0.3.4
[0.3.3]: https://github.com/tokitaari/omb/compare/0.3.2...0.3.3
[0.3.2]: https://github.com/tokitaari/omb/compare/0.3.1...0.3.2
[0.3.1]: https://github.com/tokitaari/omb/compare/0.3.0...0.3.1
[0.3.0]: https://github.com/tokitaari/omb/compare/0.2.1...0.3.0
[0.2.1]: https://github.com/tokitaari/omb/compare/0.2.0...0.2.1
[0.2.0]: https://github.com/tokitaari/omb/compare/0.1.0...0.2.0
[0.1.0]: https://github.com/tokitaari/omb/releases/tag/0.1.0
