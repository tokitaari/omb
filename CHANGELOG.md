# Changelog

This file lists all important changes to Open Message Bridge.

Format: [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). The versions follow
[Semantic Versioning](https://semver.org/):

- MAJOR: incompatible changes to the route configuration, the Helm chart values or the database
  tables.
- MINOR: new features.
- PATCH: corrections.

Before 1.0.0, incompatible changes increase MINOR, and the entry has the mark **Breaking**.
Version 1.0.0 is the first production use.

The version in `pom.xml` is always the next release. The release workflow uses the section of a
version as the text of its GitHub release. The jar, the Helm chart, the image and the git tag have
the same version (see `docs/releasing.md`). Each entry gives the pull request that made the
change.

## [Unreleased]

### Added
- The answer file of the installer has a section `[user <name>]` for each additional user of the web UI
  (#96). The section has a role and a password file. The questions of the installer also ask for these
  users. They stay after `install` and `update`, on Linux and on Kubernetes. Before, the installer made
  only the first administrator, and each run removed the users that were added by hand.
- The Ansible role `omb_rhel` has the variable `omb_restart` (#96). It restarts the bridge also when the run
  changes nothing.
- The bridge records what occurs to each message in the new table `OMB_MESSAGE_EVENT` (#98). A record
  has the time, the route, the message IDs, the source, the target and the result, but no message
  content. The bridge keeps the records for 90 days (`omb.message-history.retention`). An operator can
  use them to answer a forensic request. A failed write never stops a delivery.
- The web UI has the page *Message history* for the role `operator` (#100). It searches the records for a
  route, a time range, an ID or file name, and a result. It shows all records of one message, and it
  exports the list as a CSV file. The audit log records each search, view and export.
- The overview has the link *History* for each route (#100).
- The administration guide has a procedure to answer a forensic request in the web UI (#100).
- The counter `omb_message_history_failed_total` and the alert `OmbMessageHistoryGap` show that records
  are missing (#98).
- The Helm chart has the values `messageHistory.enabled` and `messageHistory.retention` (#98).
- The web UI has a page "Users" for admins (#99). Admins add local users, change their roles and passwords,
  and block or delete them. A change ends the open sessions of the user immediately. The users are in the
  database, and the audit log records each change. Users of the installation stay read-only on this page.
- The page "Users" has a test of the user access (#99). For a local user, it examines the password and the
  role. For an external user, it shows which role the groups of the identity provider give. A list shows
  the groups and the role from the last login of each external user.
- The installer `omb-install` can set up the web UI and the API with only HTTPS on Linux (#97). There is
  then no HTTP port, and a reverse proxy is not necessary. The installer makes a self-signed certificate, or
  it uses your own certificate. For a new installation, HTTPS is the default answer of the questions and the
  value in `answers-example.ini`.
- The Ansible role `omb_rhel` has the variables `omb_web_certificate` and `omb_web_certificate_key` for
  HTTPS (#97).
- The metric `omb_tls_certificate_expiry_seconds` also shows the certificate of the web UI (#97).

- Routes can read files from an SFTP server and write files to it (#102). The new endpoint type is `sftp`, and
  the servers are under `omb.sftp`. A dead-letter folder can also be on an SFTP server.
  - SFTP endpoints have the file order, the `.done` folder, `done-retention` and the resend of SMB endpoints.
  - The login uses a password or a private key.
  - The setting `host-key` is necessary. The bridge refuses a server with another key.
  - The web UI has forms for SFTP connections. The connection test and the overview also show SFTP servers.
- `docker-compose.yml` has an SFTP server (profile `sftp`) for the new example `config/example-sftp.yml` (#102).

### Changed
- Two users under `omb.ui.users` with the same name in capital and small letters give a clear error at the
  start (#99).
- `omb-install status` shows the address of the web UI (#97).

### Fixed
- The bridge can resend, download and delete each dead letter in a folder (#102). Before, it listed a file with a
  name such as `ä.xml` or `order?.xml`, but refused these actions.
- A resend from a dead-letter folder does not change a binary file (#102). Before, the bridge changed all content
  that was not valid UTF-8, for example in a ZIP file.
- A dead letter is always directly in its dead-letter folder (#102). Before, a `file-name` with a `/` put it into
  another folder, and the web UI did not show it. The bridge now writes `%2F` in place of `/`.
- A file with a name that SMB does not allow, such as `report_10:30.csv`, can go to a dead-letter folder on an SMB
  share (#102). Its name there is `report_10%3A30.csv`. Before, the bridge tried to park it again and again.
- A target `file-name` can correct a source file name that SMB does not allow (#102). Before, the temporary file had
  the name of the source file, and the write failed.
- The retention also deletes dead-letter files with a name that starts with `position-` (#102).
- On Linux, a run of the installer that stopped before the restart of the bridge left the old configuration
  active (#96). The next run saw no change and reported success. It now restarts the bridge.
- After a failed run, the installer on Linux left the password of a removed connection on the host (#96).
  The next run or `uninstall` now removes it.
- On Kubernetes, the installer removed the passwords of removed connections before the new pod was ready
  (#96). After a killed run, the old pod was not able to start again. The passwords now go away at the end.
- On Kubernetes, the run after a killed run does not wait for the old settings any more (#96). Before, it
  stopped when the old settings did not agree with the new passwords.
- The Helm chart gave an error when `metrics.prometheusRule.labels` had a value (#98).
- On Linux, a run of the installer wrote each password to a temporary file of Ansible for a moment (#97). A
  killed run was able to leave this file on the host. The passwords now stay in the memory.
- With `--host`, the installer also copied your own files to the host when they were in its folder, for example
  password files (#97). It now copies only its own files. The copy on the host was only there during the run.

## [0.6.0] - 2026-12-30

### Added
- The installer `omb-install` and the Ansible role `omb_rhel` support RHEL, Rocky Linux and AlmaLinux
  8.10 (#94). The host needs no restart and no change of its cgroups. The installer runs with the Python
  that each version 8 system has.

### Changed
- On version 8, the role writes normal systemd services with `podman run` (#94). Podman 4.9 has
  Quadlet only for cgroups v2, but version 8 uses cgroups v1. On all other systems, Quadlet stays.
- Spring Boot 4.2.1 instead of 4.2.0 (#95). It brings Tomcat 11.0.30, so the project does not set the
  Tomcat version itself any more.

## [0.5.1] - 2026-12-23

### Added
- The Helm chart has the list `branding.existingConfigMaps` for branding files in more than one
  ConfigMap (#92).
- The file `custom.css` in `branding-example` has nine examples (#92). Three of them are a wider page, a
  larger logo and different colors. The configuration reference explains the examples and the variables.

### Changed
- On Kubernetes, `omb-install` makes one ConfigMap for each branding file (#92). Before, all files
  together had a limit of 1 MiB. Now only the limit of each file applies. `update` moves the files of
  version 0.5.0 into the new ConfigMaps.
- The installation guide explains the ConfigMaps and the limits of the branding files (#92). It also
  gives the commands that make large logos and fonts smaller.

## [0.5.0] - 2026-12-23

### Added
- The installer `omb-install` sets up the branding of the web UI on Linux and Kubernetes (#90). The
  key `folder` in the new section `[branding]` of the answer file names a folder. It has
  `branding.yml`, the logo and the other files. The installer also asks for it. The archive has an
  example in `branding-example`.
- The Ansible role `omb_rhel` has the variable `omb_branding_files` (#90). It copies `branding.yml` and
  its files to the host.
- The ConfigMap in `branding.existingConfigMap` of the Helm chart can have a file `branding.yml` with
  the settings (#90).

## [0.4.1] - 2026-12-23

### Changed
- The name of the dump before an update has the old and the new version, for example
  `before-update-from-0.4.0-to-0.4.1-<time>.dump` (#89). Before, it had only the old version.
- `omb-install uninstall --delete-data` shows the word that you must type in quotes, in bold and in
  red (#89). The variable `NO_COLOR` switches the color off.

### Fixed
- The installer also installs over SSH on a minimal RHEL system, which has no `tar` (#88). It unpacks
  its files with Python on the bridge host. If the copy fails, it leaves no folder in `/var/tmp`.
- `dev/build-installer.py` also operates with Python 3.9, the version of macOS (#88).

## [0.4.0] - 2026-12-23

### Added
- The installer `omb-install` installs the bridge on one RHEL 9, Rocky Linux 9 or AlmaLinux 9 host
  with one command (#82). It examines the host, asks questions or reads an answer file, shows the
  changes and then runs the Ansible role `omb_rhel`. You do not install Ansible or write an
  inventory. Guide: `docs/installation-guide.md`.
- The installer runs on the bridge host, or on an admin computer with `--host` over SSH (#82). The
  admin computer needs only Python and `ssh`.
- Each release has the installer as a standard archive and as offline archives for amd64 and arm64
  (#82). The offline archives contain the images, for hosts without internet access. All archives
  are signed with cosign.
- The command `omb-install check` examines a host and changes nothing (#82). The command
  `omb-install status` shows the version, the services, the health and the last database dump.
- The command `omb-install update` installs the version of its archive (#83). It stops the bridge
  and dumps the database container first. If the new version does not become healthy, it starts the
  old version again with its old files.
- The command `omb-install uninstall` removes the bridge and keeps the data (#83). With
  `--delete-data`, it also deletes the data after a second confirmation.
- The installer also installs, updates and removes the bridge on Kubernetes, with the option
  `--kubernetes` (#84). It uses `helm` and `kubectl` directly and needs no Ansible. The database is
  an existing PostgreSQL or a CloudNativePG cluster. If a change fails, the installer goes back to
  the last Helm revision and its passwords. The Ansible role `omb_kubernetes` stays supported.
- The installer and the Ansible role `omb_rhel` also support RHEL 10, Rocky Linux 10 and AlmaLinux 10
  (#85). These systems have Podman 5 or 6.
- The installer and the Ansible role `omb_rhel` also support Ubuntu 26.04 LTS (#86). They install the
  packages with apt. If `ufw` is active, they add the rules that the bridge needs, and
  `omb-install uninstall` removes these rules.
- The Ansible role `omb_rhel` has the variable `omb_install_packages` (#82). With `false`, the role
  does not use dnf, for hosts without a package source.

### Fixed
- The installation guide and the Ansible README installed version 0.2.1 of the Ansible collection
  (#82). They now have the current version, and a test compares the versions with `pom.xml`.
- The Ansible role `omb_rhel` restarts the database container when its unit changes (#83). Before, a
  new PostgreSQL image had no effect until the next start of the host.
- The Ansible role `omb_rhel` does not start a new or stopped bridge two times in one run (#83).
- The Ansible role `omb_rhel` starts the bridge again immediately after failed starts (#85). Before,
  systemd refused a new run for some seconds ("Start request repeated too quickly").
- The administration guide told that each Ansible role rolls back after a failed update (#82). Only
  `omb_kubernetes` does this.
- An SMB source now keeps the order of its files when a folder listing skips an older file (#87).
  Before, the newer files went first when the older file waited and the next listing skipped it.
  The bridge now asks the file server for such a file, and the newer files wait while it is there.
- The warning about a file that appears after newer files comes only when the newer files were
  moved (#87). Before, it also came when the newer file failed and stayed in the folder.

## [0.3.10] - 2026-12-22

### Added
- The test lab installer `dev/testlab/testlab.py` installs a test scenario with one command (#76).
  The first scenarios are `loopback` and `network-fault`. Guide: `docs/testing/testlab.md`.
- A profile of the installer names the bridge host and the broker host (#76). The bridge host is a
  VM over SSH or a container. The broker host is Docker on the same computer or a Linux VM over SSH.
  Thus the tests also run in VMware and other hypervisors, not only in UTM on a Mac.
- The installer writes the installed version, scenario and profile to the bridge host (#76). When
  one of them changes, it removes the old installation, empties the shares and queues, deletes the
  database and installs again. It uses the Ansible collection of the release tag, not a copy that
  `ansible-galaxy` installed.
- The removal stops `omb-network.service` and `omb-postgres-volume.service` before it removes the
  network and the volume (#76). Thus the next start creates them again, also after a manual
  `podman network rm omb`.
- The command `cleanup` of the installer empties the shares, the `.done` folders and the queues,
  and starts the bridge with an empty database (#76). The command `uninstall` removes the bridge,
  the brokers and the `sudo` rule of the fault helper.
- No command of the installer changes the setup while a load test runs on the broker host, unless
  you add `--force` (#76). This also applies to a load test that started without the installer.
- The scenario `network-fault` has the mode `check-basic`: a check run of 20 minutes with cut,
  reject and flap only (#76). It works on a bridge host without tc netem.
- `dev/netfault/container-vm.sh --start-only` starts the Rocky Linux 9 container and loads the
  images, but does not install the bridge (#76). The installer then installs it with the profile
  `container`.
- The installer has the scenarios `soak`, `failures`, `api-load` and `rhel-cis` (#77). `soak` and
  `failures` do the load tests of `docs/testing/load-test.md` with the bridge in a VM. `api-load`
  starts Keycloak on the broker host and does the API load test next to the traffic. `rhel-cis`
  copies the release to the VM and starts the VM test of the role with the CIS scan.
- The load test can kill the database `omb-postgres` of the role in the VM (#77). The failure plan
  `dev/testlab/plans/failures-vm.txt` uses it.
- The new guide `docs/testing/testlab-vmware.md` tells how to make the bridge VM and the broker VM in
  VMware Fusion, VMware Workstation and ESXi (#77).
- The guides of the test lab have diagrams (#78). They show the hosts, the message path of the
  loopback routes, the scenarios, the steps of `install`, the profiles and the VMware setups. GitHub shows the Mermaid diagrams as pictures.
- The other guides have diagrams too (#79). The README shows the architecture. The configuration
  reference shows the path of a message, dead letters, SMB sources, the configuration source and
  the login. The installation guide shows the choice of method, the Kubernetes objects and the
  Quadlet units. Other diagrams show the configuration editor, the local stack, the load test,
  the network fault timetable and the VM test. The release flow and duplicate detection also have
  diagrams.
- The guides have screenshots (#80). The administration guide shows the login page, the overview,
  a stopped route, the dead letters and the configuration editor. It also shows the TLS form, the
  audit log and an example branding. The load and network fault guides show graphs and the recovery table of real
  runs. The development guide shows the RabbitMQ and IBM MQ consoles.

### Changed
- The installer adds the `sudo` rule and the chrony setting for each load test scenario, not only
  for `network-fault` (#77).

### Fixed
- `dev/loopback-setup.sh` waits until the Samba container has written its configuration before it
  adds the shares (#77). Before, a setup immediately after the start of Samba failed.
- The installer stops when it cannot read the state of the bridge host (#77). Before, an unreachable
  host was the same as a host without an installation, and the installer started a reinstall.
- The load test with `--vm` or `--fault-cmd` needs the fault helper `omb-netfault` only for a plan
  with network faults (#77). A plan with other steps only needs the connection to the bridge host.
- An SMB source keeps the order of the files again when a file waits (#81). In a poll, an older
  file that is not ready now also stops the newer files. Before, the read lock of 0.3.9 skipped
  only that file, and newer files passed it. In the third 12-hour network fault test, three files
  of bursts arrived 3 to 9 s after newer files. The log now shows a file that changed while it
  waited, and a file that appears after newer files were read.
- The Service Bus pair DPCU3 of the loopback, the load test and the network fault VM uses sessions
  (#81). Without sessions, a message arrived 60 s late after a restart of the bridge, and newer
  messages passed it. Restart the `servicebus` container to load the changed emulator
  configuration.

### Security
- Tomcat 11.0.29 instead of 11.0.27 (#81). Tomcat 11.0.27 of Spring Boot 4.2.0 has the critical
  vulnerability CVE-2026-118028. The vulnerability scan of the release stopped on it.

## [0.3.9] - 2026-12-21

### Added
- The bridge compares its clock with each SMB file server every 5 minutes (#74). The gauge
  `omb_smb_clock_offset_seconds` shows the difference. A difference of more than 60 s
  (`omb.smb-clock-check.tolerance`) gives a warning in the log and in the health details of `smb`.
  The new alert `OmbSmbClockOffset` of the Helm chart starts after 15 minutes
  (`metrics.prometheusRule.smbClockOffsetSeconds`).
- The load test stops when the clock of the bridge host differs from the computer of the test by
  more than 2 s (#74). The network fault guide has a new step: chrony corrects the clock of the VM
  immediately after a pause.
- The bridge sends each message to RabbitMQ with a fixed `message_id`: the id of the message at its
  source (#75). The header `omb-source-message-id` has the same value. A copy after a broken link
  thus has the same id, and the next route delivers it only one time. Before, 8 messages arrived
  two or three times in the 12-hour network fault test, all during RabbitMQ link faults.
- A RabbitMQ message without `message_id` uses the header `omb-source-message-id` for duplicate
  detection (#75). Thus messages from a bridge before 0.3.9 also get duplicate detection.

### Changed
- An SMB source moves a delivered file to `.done/<yyyy-MM-dd>/<HH>`, a folder for each hour (#75).
  Before, all files of a day went to one folder. With 16,000 files in that folder, a route on
  Docker Desktop for Mac read only 0.2 files per second. `done-retention` still deletes whole day
  folders. Scripts that read `.done/<yyyy-MM-dd>` must now look in the hour folders.
- The container memory chart of the load test report shows a gap while a container is down (#75).
  Before, it showed 0 MiB.

### Fixed
- An SMB source no longer depends on the clock of the file server (#74). The timer of the bridge
  now measures `stable-for`: the bridge reads a file when its size and time stayed the same for
  that time. Before, the bridge compared the file time of the server with its own clock. In the
  12-hour network fault test, the clock of the VM was 3.4 hours behind the Mac. Each file waited
  until the clock of the VM caught up, and the median delay was 3.2 hours.
- `dev/loopback-setup.sh` waits up to 2 minutes for the IBM MQ queue manager (#74). Right after
  `docker compose up`, the queue manager did not run yet, and `runmqsc` failed with `AMQ8146E`.
  The script also gives `smbcontrol` the configuration file of the Samba image. Before, it showed
  the warning "Can't load /etc/samba/smb.conf".
- The check run of the network fault guide has faults again (#74). Its faults did not fit into 20
  minutes, thus `faultplan.py` wrote no timetable. The new option `--max-length` of
  `faultplan.py` caps the length of each fault, and the guide uses `--max-length 2m`. The load test
  now refuses a timetable without steps.
- The SMB shares of `dev/loopback-setup.sh` work on Docker Desktop for macOS (#74). The Samba
  image turns on `fruit` and `streams_xattr`, which need extended attributes. With the load test
  folder of the Mac, Samba refused new files with `STATUS_NOT_SUPPORTED`. The loopback shares now
  turn off these features. The script writes each share again, so shares of an older run get the
  new settings.

## [0.3.8] - 2026-12-20

### Added
- A network fault test for long runs (#69). The helper `dev/netfault/omb-netfault.sh` makes
  network faults on the host of the bridge, for example a Rocky Linux 9 VM. The faults are delay,
  packet loss, a narrow link, a flapping link, a cut and a reject. Each fault acts on one link
  (IBM MQ, RabbitMQ, Service Bus or Samba) or on all links. Each fault ends by itself after its
  length. `dev/loadtest/faultplan.py` makes a random timetable of faults, broker restarts and
  bursts from a seed. `dev/loadtest/loadtest.py` runs the faults on the VM over SSH (`--vm`). The
  graphs of the report show each fault as a band. The report also has the recovery time of each
  fault and the warnings and errors of the bridge. The guide is `docs/testing/network-fault-test.md`.
- `dev/netfault/omb-vm-vars.yml` gives the Ansible role `omb_rhel` the loopback routes with retries
  forever (#69). The bridge runs in a VM, and the brokers run on another host.

### Changed
- `dev/loadtest/loadtest.py` writes `faults.csv` while it runs. `report.py` makes a report also
  when a run stops before its end. Then the summary comes from the files of the run (#69).
- The installation guide tells that Dependabot alerts, Dependabot security updates and CodeQL
  analysis are on, and what CodeQL examines (#69).
- The network fault guide tells for each step if you do it on the Mac or in the VM (#71). A new
  table gives the sequence of the preparation steps on the two hosts.
- RabbitMQ connections ask for a heartbeat timeout of 15 seconds (#70). Set
  `OMB_RABBITMQ_HEARTBEAT` or the Helm value `rabbitmq.heartbeat` to change it.

### Fixed
- The network fault helper works on a VM with systemd (#72). Its background jobs (the flapping
  link and the automatic end of a fault) did not get the settings of the caller. The jobs now get
  all `OMB_NETFAULT_*` settings. Also, `/bin/bash` starts the script, because SELinux can stop
  systemd from starting a script in a home directory. The load test and the guide call
  the helper as `/usr/local/sbin/omb-netfault`, because `sudo` on Rocky Linux does not search
  `/usr/local/sbin`.
- A RabbitMQ message can no longer arrive out of order after a broken link (#70). RabbitMQ kept
  the consumer of the dead connection until the heartbeat timeout. It gave that consumer one
  message after the bridge connected again. The message arrived only after the timeout, behind
  newer messages. The bridge now reads each RabbitMQ source queue as an exclusive consumer. Thus
  RabbitMQ refuses other consumers on a source queue while the bridge reads it.
- The live tests of the network fault helper wait for their echo servers to stop (#73). Before,
  Python showed the warning "subprocess is still running" at the end.

## [0.3.7] - 2026-12-18

### Added
- `done-retention` for SMB sources (#61). With this setting, a job deletes moved files from `.done`
  when they are older than the retention. By default, the job runs each hour
  (`omb.done-retention.interval`). The bridge writes each deletion to the audit log, and
  `omb_done_files_expired_total` counts it. The configuration editor has the field "Delete moved
  files after". Without `done-retention`, the bridge keeps all moved files, as before.
- The manual workflow *Release notes* (#65). It puts the current CHANGELOG section of each
  released version on its GitHub release page and keeps the *Installation* block. Use it after a
  change to the text of released versions, for example the STE rewrite of this changelog (#63).
  The script `dev/update-release-notes.sh` does the work. `docs/releasing.md` gives the steps.

### Changed
- An SMB source moves a delivered file to `.done/<yyyy-MM-dd>` instead of `.done` (#61). The date
  is the day of the move, in the time zone of the bridge. In the long soak test of 0.3.6, the
  bursts became slower and slower (from 42 s to 88 s in 4.3 hours). The cause: Samba moves a file
  into a folder with many files slowly. A move took 71 ms with 26,800 files in the folder and 2 ms
  with an empty folder. Files that a bridge moved to `.done` before stay there.
- The documentation is now in Simplified Technical English (ASD-STE100) and has a new structure
  (#62). The README is short and has a list of all guides. The new installation guide has all
  installation methods. It replaces `docs/kubernetes-deployment.md`. The new administration guide
  gives procedures for the daily tasks, for example how to add a RabbitMQ or IBM MQ connection
  after the installation. The new configuration reference has all configuration keys and Helm
  values. `docs/start-dev.md`, `docs/releasing.md`, the ADRs, the load test guide and the README
  of the Ansible collection have the same style. The test `DocsStyleTest` examines the links, the
  sentence length and the approved words of the guides.
- This changelog is now in Simplified Technical English, also the entries of earlier versions
  (#63). The content of the entries did not change. `DocsStyleTest` also examines this file.
- The test catalog `docs/testing/test-catalog.md` is now in Simplified Technical English (#64).
  Long entries are now lists with short sentences. The label "Proves" is now "Purpose". The test
  ids, commands, results and dates did not change. `DocsStyleTest` also examines this file.
- The comments in the code, scripts, workflows, Helm templates and YAML files are now in
  Simplified Technical English (#66). Each type and each public method of the main code now has a
  Javadoc comment. The new test `CommentStyleTest` examines the sentence length and the approved
  words of the comments, and finds missing Javadoc comments.
- The texts of the web UI, the error and log messages and the metric descriptions are now in
  Simplified Technical English (#67). For example, the dead letter page now says that the bridge
  keeps dead letters until you resend or delete them. The new test `UiTextStyleTest` examines
  these texts and the notes of the Helm chart. The GitHub release pages of 0.1.0 to 0.3.6 now show the
  STE text of this changelog.

### Fixed
- The inventory example in the README of the Ansible collection used the environment variable
  `IBMMQ_QUEUE_MANAGER`, which the bridge does not read. It now uses `IBMMQ_QMGR` (#62).

## [0.3.6] - 2026-12-17

### Added
- A load, soak and failure test for the DPCU loopback setup (#58):
  - `dev/loadtest/loadtest.py` sends test files through all three pairs at a set rate, with
    bursts. It makes sure that each message arrives one time, complete and in order. It records
    throughput, latency, backlog, memory and dead letters, and writes a report with graphs.
  - A failure plan (`dev/loadtest/failures-all.txt`) kills, pauses and restarts RabbitMQ, IBM MQ,
    the Service Bus emulator, PostgreSQL, Samba and the bridge while the traffic runs.
  - `dev/loadtest/apiload.py` sends web UI and configuration API requests with HTTP Basic and
    bearer tokens. At the same time, it applies configuration changes and resends dead letters.
  - The guide is `docs/testing/load-test.md`. The test catalog has the results of the first runs
    (T-212 to T-214). It also has the unit tests of the checker (T-208 to T-211), which CI runs.

### Fixed
- An SMB source no longer stops reading new files (#58). The SMB client kept directory listings in
  memory while it had an SMB 3 directory lease. With Samba 4.23, these listings became old. In the
  load test, a route waited 11 s for each file that it had moved before. It did not see new files
  for up to 13 minutes, and it wrote no log message. The bridge now turns off directory leases for
  all SMB endpoints (bean `ombSmbConfig`). Thus each poll reads the directory from the server.
- The dead-letter page of a route with a Service Bus dead-letter queue no longer leaks memory
  (#58). Each page view made a new Service Bus client with its own AMQP connection, and these
  clients stayed in memory. In the load test, the heap increased by 280 MiB in 16 minutes. The
  store now keeps one receiver for the list. It closes the receiver when the configuration
  changes or the bridge stops.
- A Service Bus message that a route receives while it stops now goes back to Service Bus
  immediately (#59). Camel kept such a message without a settlement. Thus Service Bus delivered it
  again only when its lock expired (60 s by default), and without sessions, newer messages went
  before it. The bridge now uses its own variant of the Camel Service Bus component, which
  abandons the message. The README tells that a strict order on Service Bus needs sessions,
  because after a crash a locked message still waits for its lock.

## [0.3.5] - 2026-12-15

### Changed
- The test catalog records the first complete run of the VM test with release 0.3.4 (#57). The VM
  had a CIS Level 2 Rocky Linux 9.9. All 10 checks passed, with SELinux in enforcing mode. The role
  broke no CIS rule.

### Fixed
- The CIS Level 2 test VM passes the CIS rules that failed before the role in the 0.3.4 run (#57):
  - The `%post` script of `e2e/rhel/rocky9-cis-l2.ks` masks `bluetooth.service`,
    `systemd-journal-remote.socket` and `rsyslog.service` (journald is the only logging service).
  - It gives the SSH host keys mode `0600` when `sshd-keygen@.service` makes them at the first
    boot.
  - It permits SSH only for the group `wheel`.
  - It sets the date of the last password change of the installer user.
  - The CIS scan of `e2e/rhel-quadlet-e2e.sh` uses the `PATH` of root (`/usr/sbin:/usr/bin`).
    With `sudo e2e/rhel-vm-test.sh`, the `~/.local/bin` of the user made `root_path_all_dirs`
    and `no_dirs_unowned_by_root` fail.
  - `e2e/rhel/cis-tailoring.xml` waives `ensure_root_password_configured` and `grub2_password`.
    The kickstart file contains no passwords, and each customer sets them in its own installation
    process.

## [0.3.4] - 2026-12-14

### Fixed
- The UTM guide `docs/testing/rhel-vm.md` adds `console=tty0` to the boot options of the
  installer (#56). Without it, the UTM window of an ARM64 VM showed only a cursor, because Linux
  sends its messages to the serial port. The guide also tells how to examine the kickstart URL and
  what a `404` means. A test makes sure that the URL in the guide is the URL of the kickstart file
  in the repository.
- The kickstart file `e2e/rhel/rocky9-cis-l2.ks` adds `console=tty0` to the boot options of the
  installed system (#56). Thus the login prompt shows in the UTM window.
- The kickstart file applies the CIS Level 2 Server profile in its `%post` script with
  `oscap xccdf eval --remediate` (#56). The OpenSCAP add-on of the installer stopped with "SCAP
  Security Guide not found on the system". The cause: the installer image of Rocky Linux has no
  SCAP Security Guide.
- The VM test starts with one command, `sudo e2e/rhel-vm-test.sh` (#56). It uses the Ansible that
  the user installed with `python3.12 -m pip install ansible`. It runs the end-to-end test as root
  with `TARGET=local` and `CIS_SCAN=1`, and writes `e2e-cis.log` (T-206). In the first UTM run,
  the Ansible installation with `sudo` did not operate, and the test started in container mode
  without `TARGET=local`.
- Procedure 2 of `docs/testing/rhel-vm.md` examines each CIS mount with its own `findmnt` command
  (#56). `findmnt` with more than one path showed nothing.
- The RHEL role writes an audit rule for the setuid program `/usr/bin/fusermount3`, which Podman
  installs with `fuse3` (#56). Without it, the CIS rule `audit_rules_privileged_commands` failed
  after the role on the CIS Level 2 VM (T-207). The variables `omb_audit_rules` and
  `omb_audit_privileged_commands` control it.
- The CIS tailoring file waives `file_permissions_ungroupowned` (#56). The files of the container
  image layers in `/var/lib/containers/storage/overlay` keep the groups of the images, which the
  host does not have.
- The install and verify examples use version 0.3.4 (#56).

## [0.3.3] - 2026-12-13

### Added
- The end-to-end test of the RHEL role runs on a RHEL 9, Rocky Linux 9 or AlmaLinux 9 VM with
  `TARGET=local` (#55). It applies the role to the VM and uses the published images. It also
  examines SELinux in enforcing mode (T-203):
  - The containers run as `container_t`.
  - The database volume and `/etc/omb` have the label `container_file_t`.
  - The audit log has no SELinux denials.
- The kickstart file `e2e/rhel/rocky9-cis-l2.ks` installs a Rocky Linux 9 test VM (#55). The VM
  has the CIS Level 2 Server profile, SELinux in enforcing mode, and the CIS file systems with
  their mount options. The file contains no passwords. Its test validates it with pykickstart
  (T-204).
- On a VM with OpenSCAP, the end-to-end test scans the CIS Level 2 Server profile before and after
  the role (#55). It fails when the role breaks a rule that passed before (T-205). The tailoring
  file `e2e/rhel/cis-tailoring.xml` waives the rules that a Podman host must break, each with its
  reason. At this time, it waives only IPv4 forwarding, which the Podman bridge network needs.
- `docs/testing/rhel-vm.md` tells how to make the CIS Level 2 VM in UTM on a Mac and how to do the
  test (#55).

### Changed
- The install and verify examples in `README.md`, `docs/kubernetes-deployment.md` and
  `deploy/ansible/README.md` and the Argo CD example `deploy/gitops/argocd/application.yaml` use
  version 0.3.3 (#55).

## [0.3.2] - 2026-12-13

### Fixed
- When a push of the Helm chart to ghcr.io fails, the release workflow tries it again (#53). It
  tries up to five times, with a longer wait each time. The first release run of 0.3.1 failed with
  "failed to perform "Tag" on destination: ... not found". The cause: ghcr.io did not yet tag the
  chart that it received a short time before. Only a second, manual run published the release.
- The install and verify examples in `README.md` and `docs/kubernetes-deployment.md` use version
  0.3.2 (#54).

## [0.3.1] - 2026-12-13

### Added
- `deploy/gitops/argocd/root-application.yaml` is an Argo CD Application ("app of apps") (#51).
  It watches a folder of your GitOps repository and applies the other examples from it.

### Fixed
- `docs/kubernetes-deployment.md` now gives more data about Argo CD (#51):
  - The steps of the first Argo CD installation.
  - The Secret that must exist before the first sync, and its keys.
  - How to roll back: decrease `targetRevision` or revert the commit (from chart 0.3.0).
  - What occurs with a version that does not exist.
  - Why the rollback button of Argo CD needs automated sync turned off.
  - That Argo CD does not examine the cosign signature of the chart.

  A live test with Argo CD 3.6 confirmed the steps: installation, sync of a changed value,
  self-heal, rollback to 0.2.1 and back to 0.3.0.
- The install and verify examples in `README.md` and `docs/kubernetes-deployment.md` use version
  0.3.1 (#52).

## [0.3.0] - 2026-12-13

### Added
- Releases publish the Helm chart as an OCI artifact `oci://ghcr.io/tokitaari/charts/omb` (#44).
  Sigstore cosign signs the chart, like the image. The chart is also attached to the GitHub
  release.
- The Ansible role `omb_kubernetes` installs or updates the bridge on Kubernetes or OpenShift from
  that chart (#44). It keeps passwords in a Secret and restarts the bridge when a password
  changes. It waits until the bridge is ready, and rolls back a release that does not become
  ready. It reads the same variables as the RHEL role.
- `docs/kubernetes-deployment.md` describes GitOps with Argo CD (examples in
  `deploy/gitops/argocd`), the Ansible role and plain Helm (#44). It also tells how to keep
  passwords out of Git and how to verify the signature of the chart.
- The end-to-end test of the RHEL role also runs on Rocky Linux 9 (#49). `e2e/rhel/Dockerfile.rocky9`
  builds a Rocky Linux 9 test host with dnf, firewalld and Podman with `container-selinux`. With
  `HOST_IMAGE=omb-e2e/rocky9`, the test also examines the dnf and firewalld tasks of the role.

### Changed
- The CI and release workflows pull nothing from Docker Hub (#47):
  - Trivy comes from `ghcr.io/aquasecurity/trivy` with the same digest. The workflows try up to
    five times to pull it before the scans.
  - The workflows build the image with the Temurin image of `mirror.gcr.io` and the digest that
    the `Dockerfile` pins.

  The release of 0.2.1 failed one time, because Docker Hub reset the connection while the
  workflow pulled Trivy.
- The web UI uses htmx 4.0.2 instead of 2.0.11 (#48, replaces Dependabot #39). The page keeps the
  behavior of htmx 2:
  - The page does not show error responses, such as 401 after the session ended.
  - Requests have no time limit.
  - The configuration form marks the target and swap of its buttons as `:inherited`.
  - The Edit and Remove buttons of the configuration page still send their route or connection.
    The reason for this change: htmx 4 sends the value of a clicked button only for submit buttons.

  htmx 4 has no setting for scripts in loaded content. The Content Security Policy
  (`script-src 'self'`, no inline scripts, no eval) still blocks them, as it blocks htmx
  expressions.
- `dev/release.sh check` compares `omb_version` of each role of the Ansible collection with the
  version in `pom.xml` (#44). Before, it examined only `omb_rhel`.

## [0.2.1] - 2026-12-12

A correction for a start without users when a mounted configuration file is missing, and
dependency updates.

### Added
- The README tells how to try a released image locally with only PostgreSQL (#45).

### Fixed
- The bridge does not start when `spring.config.location` or `spring.config.additional-location`
  gives a folder where a file is necessary (#45). Its log shows the folder. Before, Spring Boot
  skipped such a folder without an error. `docker run -v` makes an empty folder when the mounted
  file does not exist on the host. The bridge then started without the settings of that file, for
  example without a user who can log in. The check ignores locations with `optional:` or with `/`
  at the end.

### Changed
- The CI workflow downloads the jar for the vulnerability scan with `actions/download-artifact`
  8.0.2 instead of 7.0.0 (#46, from Dependabot #38).
- The TLS tests make their certificates with Bouncy Castle `bcpkix-jdk18on` 1.87 instead of 1.85
  (#46, from Dependabot #40). This is only for tests. It is not in the jar or the image.

## [0.2.0] - 2026-12-12

This version adds security hardening of the bridge, its build and its deployment. It also adds an
optional built-in PostgreSQL database, a hardened distroless image, OpenShift support, deployment
on RHEL 9 with Podman, and the Apache License 2.0. Read the **Breaking** entries before you update.

### Added
- The Helm chart can run its own PostgreSQL database with `postgresql.enabled: true` (#35). The
  CloudNativePG operator controls it:
  - One instance, or a primary with standbys, synchronous replication and automatic failover.
  - TLS with a verified server certificate, and a generated password.
  - With the Barman Cloud plugin: continuous backups to S3, Azure Blob Storage or Google Cloud
    Storage, and restore from a backup.
  - The database stays when you uninstall the release.

  An existing database stays the default.
- The bridge limits failed logins of local users (#32):
  - After 5 failures, the bridge locks a user name for that client address.
  - After 20 user names from one client address, the bridge locks that address for all user
    names.
  - Each lock stays for 15 minutes (`omb.ui.login.*`, Helm values `ui.login.*`).
  - A locked form login tells this. HTTP Basic gets 429 with `Retry-After`. The audit log keeps
    each lock as `login.locked`.
- The web UI sends a Content-Security-Policy that permits only the scripts, styles, fonts and
  images of the bridge (#32). It also sends `Referrer-Policy` and `Permissions-Policy` headers. The
  page scripts moved from inline code into `/js/omb.js`.
- The audit log keeps each view of a dead-letter page as `dead-letter.view` (#32).
  `omb.ui.hide-dead-letter-content` (Helm value `ui.hideDeadLetterContent`) hides message content
  and refuses downloads. The page continues to show failure details and headers.
- The bridge also writes each audit entry as a log line of the logger `omb.audit`, with key-value
  fields (#32). Thus a log collector can send the audit trail to a SIEM, also as JSON with Spring
  Boot structured logging.
- The audit log keeps connection tests in the editor and the API as `config.test`, with the failed
  endpoints (#32).
- The overview shows each RabbitMQ and IBM MQ connection that uses TLS without host name
  verification (#32). When the bridge builds such a connection, it writes a warning to the log.
- You can set the session timeout of the web UI with `OMB_SESSION_TIMEOUT` (Helm value
  `ui.sessionTimeout`, default 30 minutes) (#32).
- Each pull request and release scans the jar and the container image with Trivy (#36). The scan
  fails on HIGH and CRITICAL vulnerabilities that have a correction. All actions of the workflows
  have a fixed commit.
- Each build makes a CycloneDX software bill of materials (#36, #41). It is in the jar, attached to
  each GitHub release as `omb-<version>.cdx.json` (included in `SHA256SUMS`), and attached to the
  image as an attestation. The release workflow signs released images with Sigstore cosign
  (keyless). Dependabot proposes updates each week for Maven dependencies, GitHub Actions and the
  base image.
- The Helm chart can add a NetworkPolicy with `networkPolicy.enabled=true` (#36). It lets in only
  the given peers to the web UI and management ports. It lets out only DNS and the broker,
  database, SMB and HTTPS ports.
- The tables can belong to a separate migration user (#36) (`database.migrationUsername`, password
  under `OMB_DB_MIGRATION_PASSWORD`). Then the user of the bridge can add audit log entries, but it
  cannot change or delete them.
- The Helm chart runs on OpenShift (#37). It finds OpenShift (`openshift: auto`) and then does not
  set the user, group and fsGroup ids. The `restricted-v2` security context constraint gives them.
- The Ansible collection `tokitaari.omb` installs the bridge on Red Hat Enterprise Linux 9 with
  Podman Quadlet (#42). Its role `omb_rhel` does these steps:
  - It runs the image as a systemd service, with the same limits as on Kubernetes.
  - It keeps passwords in Podman secrets.
  - It can run PostgreSQL as a second container, with a daily dump.
  - It opens firewalld.
  - It updates the image with `podman auto-update`. If a new image does not become healthy, it
    rolls back to the previous image.
- The image contains a health probe without shell or curl (#42):
  `java -cp /app/BOOT-INF/classes io.github.tokitaari.omb.tools.HealthProbe` examines the liveness
  endpoint. Use it for container health checks outside Kubernetes.
- Open Message Bridge has the Apache License 2.0 (#42):
  - `LICENSE` and `NOTICE` are in the repository and in the image under `/licenses/`.
  - The image has the label `org.opencontainers.image.licenses=Apache-2.0`.
  - The pom, the Helm chart and the Ansible collection give the license.
  - The license files of the base image and the Java runtime stay in the image.

### Changed
- **Breaking:** route expressions (`filter`, `transform`, `file-name`) can use only message data
  (#32): the body, headers, dates, ids and some string methods. The bridge refuses expressions that
  read environment variables, system or Spring properties, call beans or use reflection. Without
  this rule, a person who edits routes can read all secrets of the pod or run code. Database mode
  always applies the rule. In file mode, the bridge stops at start, unless
  `omb.config.unrestricted-expressions` is set.
- **Breaking:** probes and Prometheus metrics moved to the management port 8081
  (`OMB_MANAGEMENT_PORT`) (#32). Port 8080 serves only the web UI and the API. The Helm chart has
  the Service ports `http` (8080) and `management` (8081), not one `management` port on 8080.
  Thus an ingress must now go to port `http`. Health shows its components (broker hosts, errors)
  only to admins.
- **Breaking:** local users need a bcrypt, argon2, pbkdf2 or scrypt password hash (#32). With
  `{noop}` or fast hashes such as `{sha256}`, the bridge does not start.
- **Breaking:** the built-in configuration has no default passwords (#32). The database password
  must be set. Unset RabbitMQ and IBM MQ passwords stay empty, not `omb-secret`.
  `config/dev-local.yml` has the passwords of the local compose stack.
- Behind an ingress, the bridge trusts `X-Forwarded-*` headers from private addresses (#32). Thus
  the session cookie is `Secure` behind TLS, the OIDC redirect URI uses `https`, and login locks
  see the real client address. The session cookie is `SameSite=Lax`.
- Unexpected errors of the configuration API answer with a reference to the log line, not with the
  exception text (#32).
- The bridge makes and updates its database tables with Flyway (#36). Before, it ran `schema.sql`
  at each start. An existing database keeps its data and gets only the missing tables.
- The pod no longer mounts a service account token (#36) (Helm value
  `automountServiceAccountToken`, default `false`). The install notes show a warning when the
  chart makes the Secret from passwords in the values.
- The container base image has a fixed digest (#36). The image installs the Ubuntu security
  updates that the base image does not have, for example the glibc correction for CVE-2026-136270.
- The image is hardened (#37):
  - `jlink` removes all modules from the Java runtime (Eclipse Temurin 21) that the bridge does not
    need.
  - The base is the distroless image `gcr.io/distroless/base-nossl-debian13`, without shell or
    package manager.
  - Both base images have a fixed digest.
  - It replaces the Ubuntu-based Temurin JRE image of PR 36. Thus the security updates with
    apt-get are not necessary.
  - A Trivy scan finds 10 low or unrated findings in the operating system, not 155. The image is
    approximately half the size.
  - The image runs as user `nonroot` (65532). The default user, group and fsGroup ids of the Helm
    chart are the same. The image also operates with all other user ids.
- `dev/release.sh check` also compares the version of the Ansible collection and the
  `omb_version` of the role with the version in `pom.xml` (#42). They must be the same.

### Fixed
- An SMB target file name from message data went out of the target directory with `..` or a `/`
  at the start (#32). Thus it was possible to overwrite files at other locations on the share. Such names, empty or
  `.` path parts, the temporary prefix of the bridge and Windows device names are now message
  errors. They go to the dead-letter endpoint.
- The Azure Service Bus client now uses proton-j 0.35.0 (#36), which corrects CVE-2026-66274
  (denial of service through deeply nested AMQP types).

## [0.1.0] - 2026-12-11

The first release, with all features up to this date.

### Added
- Releases (#31):
  - The version in `pom.xml` is always the next release. It is the same as `version` and
    `appVersion` of the Helm chart.
  - When a merge to `main` brings the CHANGELOG section of that version, the release workflow runs
    all tests. It then publishes the image `ghcr.io/tokitaari/omb:<version>` (linux/amd64 and
    linux/arm64) and a GitHub release with the tag `<version>`. The release has this section as
    its text, and the jar, the Helm chart and their SHA-256 checksums attached.
  - `dev/release.sh` makes sure that the versions agree. Each pull request runs it and all tests.
    It fails when its version is already released.
- The web UI footer and `/actuator/info` show the git commit next to the version (#31). Thus you
  can identify builds between two releases, which have the same version.
- You can download dead letters from the web UI as the original bytes (#34). When the original SMB
  file name is known, the file has that name. The bridge writes each download to the audit log
  (`dead-letter.download`).
- Scripts can call the API with bearer tokens from the identity provider (#33). For example, a
  script can use the client credentials flow of a Keycloak service account or an Entra ID app
  registration:
  - Settings: `spring.security.oauth2.resourceserver.jwt.issuer-uri` with the necessary
    `audiences` (Helm values `api.jwt.issuerUri` and `api.jwt.audiences`).
  - The roles come from the token, like those of a web UI login.
  - The audit log shows the client. It keeps refused tokens without the token.
  - You can turn off HTTP Basic with local users with `omb.api.basic-auth: false` (Helm value
    `api.basicAuth`).
- You can turn off the default RabbitMQ and IBM MQ connections (#28). The settings are
  `omb.rabbitmq.enabled: false` and `omb.ibmmq.enabled: false`. The Helm values are
  `rabbitmq.enabled` and `ibmmq.enabled`, both `true` by default. Thus a bridge with only SMB shares, Service Bus or
  named connections does not need such a broker, and it becomes ready without one. When a default
  connection is off:
  - The bridge does not open it, and readiness does not examine it.
  - The editor shows it as switched off.
  - The bridge refuses routes that use it: at start, at validation and in the connection test.
- Web UI roles can come from several claims, and each bridge role can have several roles or
  groups of the identity provider (#30):
  - `omb.ui.oidc.roles-claims` (for example `[roles, groups]`), and `viewer-roles`,
    `operator-roles` and `admin-roles` (Helm values `ui.oidc.rolesClaims`, `viewerRoles`,
    `operatorRoles`, `adminRoles`).
  - Thus you can use the directory groups of a customer, such as Entra ID group object ids, LDAP
    distinguished names or Keycloak group paths. You do not need new roles or attributes.
  - A configured name without a slash also agrees with a Keycloak top-level group path. It never
    agrees with a group of that name at a different position in the tree.
  - When Entra ID does not send the groups of a user in too many groups, the bridge writes a
    warning to the log.
- The web UI can show its own logos in dark mode (#27): `omb.branding.logo-dark` and
  `omb.branding.footer.logo-dark` (Helm values `logoDark` and `footer.logoDark`). They are
  optional and operate like `colors-dark`. Without them, the light logos also show in dark mode.
  In mode `auto`, the browser uses the logo for the system setting.
- The environment badge can have its own color in dark mode (#29):
  `omb.branding.environment.color-dark` (Helm value `environment.colorDark`). It is optional.
  Without it, the badge keeps `environment.color`.
- The web UI can show the branding of a customer (#26), configured under `omb.branding` (Helm
  value `branding.settings`):
  - The product name in the navigation bar, tab titles and login page.
  - A logo and a favicon.
  - The primary, navigation and background colors.
  - A font with its own WOFF2 files.
  - A footer line with up to 3 links and the bridge version.
  - An optional small logo in the footer, with alt text and link, for example of a parent group.
  - A welcome text on the login page, and an extra style sheet.

  The files come from a mounted folder (`omb.branding.assets-dir`, Helm value
  `branding.existingConfigMap`). The bridge reads them one time at start and serves them itself,
  never from external sites. Thus the UI also operates without internet access. Incorrect colors,
  texts, links or files stop the start, with a message that gives the setting. The bridge writes
  warnings to the log for colors with too little contrast.
- The web UI has a dark mode (#26). By default, it follows the system setting.
  `omb.branding.mode` can set it to `light` or `dark`. `omb.branding.colors-dark` sets the brand
  colors for dark mode.
- The web UI can show an environment badge such as PROD or TEST (`omb.branding.environment`)
  (#26). The badge shows in the navigation bar, on the login page and in the browser tab title. The footer can show an
  optional "Powered by Open Message Bridge" line.
- Message errors go to the dead-letter endpoint immediately (#25):
  - A message error is a message with one of these problems:
    - Its filter or transform fails.
    - The bridge cannot convert its body.
    - The bridge refuses its SMB file name.
    - It is too large for the target.
  - Too large means: IBM MQ reasons 2030 and 2031, RabbitMQ `larger than configured max size`,
    Service Bus message size exceeded.
  - Such a message goes to the dead-letter endpoint after the first attempt. The route continues
    with the next message.
  - Routes can add their own error classes with `redelivery.dead-letter-immediately-on`, also in
    the route form of the editor.
  - Dead letters have the new header `ombDeadLetterKind` (`message-error` or
    `retries-exhausted`). The web UI marks message errors.
- Routes can share a dead-letter queue for each system (#24). Several routes can use the same IBM
  MQ, RabbitMQ or Service Bus queue on the same connection. Each route then shows, resends, deletes
  and expires only the dead letters whose `ombDeadLetterRoute` has its id. The dead-letter page
  shows the other routes that share the queue. It counts the messages that belong to none of
  them, and does not touch these messages. One dead-letter queue for each route stays the
  recommended setup.
- The RabbitMQ and IBM MQ connection forms of the configuration editor have a TLS section (#23):
  - TLS off, on, or off with the settings kept.
  - CA file or truststore; client certificate and key, or keystore; password references; host
    name verification.
  - For IBM MQ: the cipher suite and the peer name.
  - The connection lists have a TLS column, also for the `default` connections.
- The connection test tells the cause of TLS failures of RabbitMQ and IBM MQ connections in plain
  words (#23). Examples:
  - An untrusted or expired server certificate.
  - A host name that is not in the certificate.
  - A missing client certificate.
  - A port without TLS.
  - The IBM MQ reasons 2393, 2397, 2398, 2399, and a refused channel negotiation (AMQ9503).
- TLS for RabbitMQ and IBM MQ connections (#22):
  - A named connection gets a `tls` block. The default connections use `omb.rabbitmq.tls` and
    `omb.ibmmq.tls` (Helm values `rabbitmq.tls` and `ibmmq.tls`).
  - The certificate authority to trust comes from a PEM file (`ca`) or a PKCS12 truststore.
  - A client certificate turns on mutual TLS. It comes from PEM files (`certificate`,
    `private-key`, also encrypted keys) or a PKCS12 keystore.
  - The bridge verifies host names, unless `verify-hostname: false`.
  - IBM MQ connections set the `cipher-suite` of the channel (standard Java names). They can
    examine the distinguished name of the queue manager with `peer-name`.
  - Passwords of keys and stores are `${VAR}` references to the Secret. In database mode, the
    files must exist.
  - Connections without `tls` stay unencrypted. Thus configurations from before operate without
    changes.
- The gauge `omb_tls_certificate_expiry_seconds` (#22) shows the seconds until the first loaded CA
  or client certificate of each TLS connection expires. The PrometheusRule of the chart has the
  alert `OmbTlsCertificateExpiresSoon`. It starts `metrics.prometheusRule.certificateExpiryDays`
  (default 14) days before the expiry.
- The Helm value `tls.secrets` (#22) mounts Secrets with certificates (for example from
  cert-manager) read-only into the pod.
- A local TLS setup (#22):
  - `dev/tls/generate-certs.sh` makes a test CA with server and client certificates.
  - The docker compose profile `tls` starts a RabbitMQ broker with mutual TLS (port 5671). It also
    starts an IBM MQ queue manager `QM3` with a TLS channel (port 1415).
  - `config/dev-tls.yml` has routes between them.
  - Section 9 of the development guide describes the setup.
- Several RabbitMQ brokers and IBM MQ queue managers (#20):
  - You define more connections under `omb.rabbitmq.connections.<name>` and
    `omb.ibmmq.connections.<name>`. Source, target and dead-letter endpoints use them with
    `connection: <name>`.
  - Endpoints without a connection continue to use the broker and queue manager of the deployment
    settings, now with the name `default`. Thus configurations from before operate without
    changes.
  - Each named connection has its own connection factory and Camel component. The setup is the
    same as for the default connection: cached, transacted IBM MQ sessions and RabbitMQ publisher
    confirms.
  - Passwords are references to the Kubernetes Secret, such as `${OMB_RABBITMQ_PARTNER_PASSWORD}`.
    Database mode refuses plain passwords.
  - A changed connection restarts only the routes that use it. The bridge closes connections that
    no route uses.
  - The configuration editor has forms for both types of connection, and each endpoint can select
    one. The connection test uses the connection of the endpoint.
  - Readiness, the overview and `ombDeadLetterSource` show the named connections (for example
    `ibmmq:central:ORDERS.OUT`).
- A DPCU loopback test setup for the local stack:
  - `dev/loopback-setup.sh` makes six SMB shares. For three loopback pairs, it makes:
    - An IBM MQ queue with an alias queue.
    - A RabbitMQ fanout exchange bound to a queue.
    - A topic with a subscription in the Service Bus emulator.
  - Each route has its own dead-letter queue.
  - `config/loopback-test.yml` has the six routes.
  - With `--verify`, the script sends a file through each pair and makes sure that it comes back.
  - `--api` loads the routes into a bridge in database mode. `--dry-run` only shows what the
    script does.
- A development guide `docs/start-dev.md` (#16). It has these topics:
  - Prerequisites and ports.
  - How to build and run single tests.
  - How to start the local stack and the bridge (also with Maven and from the IDE).
  - The dev logins and test messages for each example route.
  - The Service Bus emulator, stop and reset, and troubleshooting.

  Git ignores files with the name `*.local.yml`, for local configuration.
- A local quick start (#15). `config/dev-local.yml` has the local dev users `ada`, `otto` and
  `vera`. `config/dev-oidc.yml` connects to a Keycloak in docker compose (profile `keycloak`, port
  8180). Its realm has a user for each role and one user without a bridge role. The README tells how to
  build, test, start and log in.
- Azure Service Bus queues as dead-letter endpoints (#14):
  - The bridge shows, resends, deletes and expires these dead letters like the others.
  - When the bridge looks for a dead letter, the messages before it do not use up the max delivery
    count of the queue.
  - Dead letters from a Service Bus session keep the session id (`ombDeadLetterSessionId`). A
    resend sends them back to that session.
  - You can only delete dead letters of a route whose source is a Service Bus topic, because a
    resend goes to each subscription.
- Azure Service Bus as source and target (#13):
  - Endpoints `type: servicebus` with a `queue`, or a `topic` (as source with a `subscription`),
    and optional `sessions: true`.
  - You define namespaces under `omb.servicebus.<name>`. They sign in with a SAS connection string
    from the Secret, or with Microsoft Entra ID (workload identity, managed identity).
  - Sources use peek-lock, one message at a time. They complete a message only after the
    delivery. The bridge renews the lock while the route retries.
  - Messages to Service Bus have their source id as `MessageId`. Thus Service Bus duplicate
    detection drops a message that the bridge sends two times.
  - The connection test, the configuration editor, the JSON schema and the API support Service
    Bus.
- Helm values `serviceAccountName` and `podLabels` (#13), for example for Azure workload identity.
- Dead-letter endpoints have the setting `retention` (#12), for example `retention: 30d`:
  - A job deletes dead letters that are older, each hour. It writes each deletion to the audit log
    (`dead-letter.expire`), and `omb_dead_letters_expired_total` counts it.
  - Without `retention`, the bridge keeps dead letters, as before.
  - The dead-letter page shows when each message expires. The configuration editor has a field for
    it.
- SMB sources have the setting `stable-for` (#11). The bridge reads a file only after it did not
  change for this time (default `1s`, as before). Thus the bridge does not read files too early
  from applications that write slowly or pause during the write. The configuration editor has a
  field for it.
- Configuration editor in the web UI (#10), page *Configuration* for admins:
  - You edit routes and SMB connections in forms, or directly as YAML or JSON text.
  - *Validate* shows errors, or the changes and a colored diff to the active version.
  - *Test connections* makes sure that the queues, exchanges and shares exist. It sends nothing.
  - *Apply* stores a new version with a comment.
  - You can look at versions with their diff and restore them. You can import and export the
    configuration as files.
  - With `omb.config.source=file`, the editor validates and exports, but it does not apply.
- `POST /api/config/test` runs the connection test for a configuration (#10).
- Route configuration from the database (#9):
  - With `omb.config.source=database`, the bridge stores the routes and SMB connections as
    versions in PostgreSQL (table `OMB_CONFIG_VERSION`, with user, time, comment and diff).
  - At the first start, the routes from `omb.config.seed-file` become version 1.
  - The default `omb.config.source=file` keeps the configuration in files (GitOps). It is
    read-only while the bridge runs.
- Changes to the configuration without a restart (#9):
  - The bridge stops, builds again and starts only the added, changed and removed routes.
    Messages that are in progress finish first. All other routes continue to run.
  - If a route cannot start, the bridge puts back the previous routes and refuses the change.
  - You can restore each earlier version as a new version.
- REST API `/api/config` for admins (#9):
  - Export as YAML or JSON, validation with precise error paths and a diff to the active version,
    apply, list of versions, and restore.
  - Scripts can log in with HTTP Basic and a local user. Browser sessions need the CSRF token.
  - The audit log keeps applied changes, restores and failed attempts. It does not keep
    successful HTTP Basic requests as logins, but it keeps failed requests.
- The published JSON schema of the configuration at `/api/config/schema` (#9), for editors and CI
  checks.
- Helm chart value `configSource` (`file` or `database`) (#9).
- Web UI on the HTTP port of the bridge (#8):
  - *Overview* (role `viewer`): routes with source, target, status and counters, and the state of
    the RabbitMQ, IBM MQ, database and SMB connections. It refreshes each 5 seconds.
  - *Stop* and *Start* for each route (role `operator`). A stopped route stays stopped after a
    restart (table `OMB_ROUTE_STATE`).
  - *Dead letters* for each route (role `operator`), with failure details and content, each with
    *Resend* and *Delete*.
  - *Audit log* (role `admin`), with logins, failed logins and each change (table
    `OMB_AUDIT_LOG`).
- Login for the web UI (#8):
  - Local users under `omb.ui.users`, with password hashes.
  - OIDC (Keycloak, Microsoft Entra ID, ...) through `spring.security.oauth2.client.*`. The roles
    come from a claim (`omb.ui.oidc.roles-claim`, default `roles`).
  - A role includes the lower roles (`admin` > `operator` > `viewer`).
  - Probes and `/actuator/prometheus` stay open.
- Resend of dead letters (#8). The bridge writes the message back to the source of the route.
  There, the route processes it again after the messages that wait before it. The bridge removes
  it from the dead-letter endpoint only after the source accepted it. The new headers
  `ombDeadLetterId` and, for files, `ombDeadLetterFileName` identify the message and keep the
  original file name.
- Helm chart: `ui.usersSecret` (local users from a Secret) and `ui.oidc.*` (identity provider,
  client secret from the Secret) (#8).
- Health check `smb` for the configured SMB shares (#8). The web UI and `/actuator/health` show it.
  It has no effect on readiness.
- Failure details on dead letters (#6). Each message that goes to a dead-letter endpoint has
  `ombDeadLetterRoute`, `ombDeadLetterSource`, `ombDeadLetterReason`, `ombDeadLetterFailedAt` and
  `ombDeadLetterAttempts`, as RabbitMQ headers or IBM MQ message properties. For an SMB dead-letter
  directory, the details are only in the log.
- Prometheus counter `omb_dead_letters_total{route}` (#6), with 0 from the start. Also an
  optional `PrometheusRule` in the Helm chart (`metrics.prometheusRule.enabled`). Its alert
  `OmbDeadLetters` starts when a route moves a message to the dead-letter endpoint.
- Kubernetes deployment (#5):
  - A container image (`Dockerfile`, non-root, layered Spring Boot jar).
  - The Helm chart `deploy/helm/omb` with exactly one replica and the `Recreate` strategy. Each
    route has a single consumer to keep the order. Thus the chart refuses a `replicaCount` other
    than 1.
  - Routes from a ConfigMap, and passwords from an existing Secret or a Secret that the chart
    makes.
  - A read-only root file system, liveness, readiness and startup probes, Prometheus scrape
    annotations, and an optional ServiceMonitor.
- Health groups for the probes (#5). Liveness examines only the application itself. Thus a broker
  outage never restarts the pod. Readiness also examines RabbitMQ, IBM MQ and the database.
- Prometheus metrics at `/actuator/prometheus`, with message counters for each route (#5).
- End-to-end test in a local kind cluster, `e2e/kind-e2e.sh` (#5). It installs the chart next to
  RabbitMQ, IBM MQ, Samba and PostgreSQL. It examines the delivery, a pod restart with 20 messages
  in transit, and a broker outage.
- SMB shares as source and target (#4), with connections under `omb.smb.<name>`:
  - As source, each file becomes one message, oldest first. The bridge reads a file only when it
    did not change for one second. It skips hidden files. It moves delivered files to `.done`
    (`after-read: move`) or deletes them (`after-read: delete`).
  - As target, each message becomes one file. The bridge writes it with a hidden temporary name
    and changes the name when the file is complete. The name comes from `file-name`, the source
    file, or a unique default.
- The bridge refuses SMB file names that contain `: * ? " < > | \` or control characters (#4). The
  route retries the message or moves it to the dead-letter endpoint. Without this check, the SMB
  server keeps the content in an alternate data stream of an empty file. The bridge then
  acknowledges the message, but the content is lost. A name such as `now:yyyy` showed this
  problem during development. Write Camel expressions in the Spring configuration as
  `$simple{...}`, because Spring resolves `${...}` itself.
- Duplicate detection (#3). Each route keeps the ids of processed source messages in PostgreSQL
  (table `CAMEL_MESSAGEPROCESSED`). It skips a message that it delivered before. The bridge
  deletes the ids after `omb.idempotency.retention` (default 7 days). Messages without an id are
  never duplicates.
- `message-format` for IBM MQ targets (#3). `mqstr` (default) writes plain MQSTR messages without
  JMS header for receivers that do not use Java. `jms` keeps the JMS RFH2 header.
- Bridge routes (#2). You configure routes under `omb.routes`. A route has these parts:
  - Source and target.
  - Optional filter and transformer (Camel Simple).
  - Retries with exponential back-off (always by default).
  - An optional dead-letter endpoint for messages that fail after the last retry.

  The first connectors: IBM MQ and RabbitMQ in the two directions.
- Guaranteed delivery and order (#2). The bridge acknowledges a source message only after the
  target confirmed it (RabbitMQ publisher confirms with `mandatory`, IBM MQ transacted sessions).
  Each route has a single consumer.
- Test catalog `docs/testing/test-catalog.md` (#1). It has each automated test and manual live
  check, with its purpose, steps, expected result and the results of each run.
- Project skeleton: Java 21, Spring Boot and Apache Camel (decision in
  `docs/adr/0001-technology-stack.md`), and `docker-compose.yml` with RabbitMQ, IBM MQ, Samba and
  PostgreSQL for local development.
- `CHANGELOG.md`.

### Changed
- The version no longer ends in `-SNAPSHOT` (#31). The default image of the Helm chart is
  `ghcr.io/tokitaari/omb`, not `omb`. Thus the chart installs the released image of its version
  without more settings.
- The dead-letter page shows binary content as a hex dump of the first 4 KB (#34). An example is
  a PDF file from an SMB share. Before, it showed such content as text that you cannot read. It shows text only up to 64 KB. Thus
  very large messages do not make the page slow.
- The Helm values `ui.oidc.viewerRole`, `operatorRole` and `adminRole` are empty by default
  (#30). The bridge still uses `omb-viewer`, `omb-operator` and `omb-admin` when no role is
  configured. Thus installations from before operate as before.
- The web UI has a footer with the bridge version and a default favicon (#26). Destructive
  buttons such as *Stop*, *Delete* and *Remove* have a red outline. Thus they are different from
  primary buttons, also with a red brand color.
- Routes with a dead-letter endpoint no longer retry message errors (#25). Before, such a message
  blocked its route for all retries, or always with `max-redeliveries: -1`. Routes without a
  dead-letter endpoint still retry them. The log tells one time for each message that a
  dead-letter endpoint can keep it.
- The DPCU loopback setup has one shared dead-letter queue, `rabbit_dlq_DPCU2`, for the two routes
  of the RabbitMQ pair (#24). Thus the setup tests shared and separate dead-letter queues. The
  other pairs keep one dead-letter queue for each route.
- The bridge refuses a configuration in which two routes use the same SMB directory for dead
  letters (#24). Files have no route. Thus the bridge cannot know which dead letter belongs to
  which route.
- The RabbitMQ of docker compose makes the queues of the example routes when it starts (#15). Thus
  `config/example-routes.yml` runs without manual steps.
- Route ids can contain only letters, digits, `.`, `_` and `-`, with a maximum of 100 characters
  (#9). Thus Camel endpoint names and database columns can use them.
- Configuration in the database can use `${...}` only for SMB passwords (#9). The reference must be
  a variable from the Kubernetes Secret. The bridge refuses plain-text passwords. Camel expressions
  in `filter`, `transform` and `file-name` can use `${...}` as before.
- The bridge always writes IBM MQ dead letters in JMS format (#6), whatever `message-format` says.
  IBM MQ removes message properties, and thus the failure details, from plain MQSTR messages.
- IBM MQ connections are cached and shared (#4). Before, the bridge opened a connection for each
  message. Many opened and closed connections made the IBM MQ client fail with a
  `NullPointerException`.

### Fixed
- Routes with the same dead-letter queue saw the dead letters of the other routes (#24). The
  dead-letter page of one route showed the messages of the other route. A resend from there sent
  them to the incorrect source, and the retention deleted them by the rules of the incorrect
  route.
- `docs/start-dev.md` tells how `mvn verify` finds Docker when Testcontainers shows
  `Could not find a valid Docker environment`. This occurs on a Mac whose `docker` uses the socket
  of its own context. Export `DOCKER_HOST` from that context, or permit the default Docker socket
  in Docker Desktop.
- `dev/loopback-setup.sh` shows the commands in its hints on a line of their own and without
  quotes. When you copied a command at the end of a sentence together with the closing quote,
  zsh waited at `quote>`.
- You can paste the commands in `README.md` and `docs/start-dev.md` into zsh, the default shell
  on macOS. Before, zsh gave the `# comments` after the commands to the command as arguments. Thus
  `dev/loopback-setup.sh` stopped with `unknown option: #`. The script now explains that error.
  When you start it with `zsh` or `sh`, it starts again with bash. It waits for the RabbitMQ
  management API, which answers some seconds after the container is healthy.
- `dev/loopback-setup.sh` runs with the bash 3.2 of macOS. It stopped with `bad array subscript`,
  because it used a negative array index and an associative array (bash 4).
- docker compose runs IBM MQ and the SQL Server of the Service Bus emulator as `linux/amd64`. Thus
  they start on a Mac with Apple silicon. Before, Docker refused them, because they have no arm64
  image.
- The Service Bus integration test waits until the bridge completes the source message. Before,
  it examined this immediately. The bridge completes the message after the exchange is done,
  which can be a short time after the target has the copy. Thus the test failed sometimes.

[Unreleased]: https://github.com/tokitaari/omb/compare/0.6.0...HEAD
[0.6.0]: https://github.com/tokitaari/omb/compare/0.5.1...0.6.0
[0.5.1]: https://github.com/tokitaari/omb/compare/0.5.0...0.5.1
[0.5.0]: https://github.com/tokitaari/omb/compare/0.4.1...0.5.0
[0.4.1]: https://github.com/tokitaari/omb/compare/0.4.0...0.4.1
[0.4.0]: https://github.com/tokitaari/omb/compare/0.3.10...0.4.0
[0.3.10]: https://github.com/tokitaari/omb/compare/0.3.9...0.3.10
[0.3.9]: https://github.com/tokitaari/omb/compare/0.3.8...0.3.9
[0.3.8]: https://github.com/tokitaari/omb/compare/0.3.7...0.3.8
[0.3.7]: https://github.com/tokitaari/omb/compare/0.3.6...0.3.7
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
