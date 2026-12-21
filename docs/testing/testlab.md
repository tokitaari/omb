# Test lab installer

This guide tells you how to install, update, clean and remove a test setup with one command. The
installer `dev/testlab/testlab.py` installs a test scenario on two hosts:

- The **bridge host**: a Rocky Linux 9 VM. The installer installs the bridge on it with the Ansible
  role `omb_rhel`.
- The **broker host**: a computer with Docker. It runs IBM MQ, RabbitMQ, the Service Bus emulator
  and Samba of the DPCU loopback setup.

The installer runs on your computer. It connects to the bridge host over SSH and runs Ansible from
your computer. The broker host can be your computer (`local`) or a Linux VM that the installer
reaches over SSH. A profile file names the two hosts. Thus the installer works with UTM, VMware
Fusion, VMware Workstation, ESXi, vSphere and other hypervisors. To make the VMs in VMware, refer
to [testlab-vmware.md](testlab-vmware.md).

## Scenarios

| Scenario | What the installer installs | What `run` does |
|---|---|---|
| `loopback` | The bridge with the six loopback routes of DPCU1 to DPCU3, and the brokers | Sends one file through each pair and waits until it comes back |
| `network-fault` | The routes with retries forever, and the fault helper `omb-netfault` with the tc netem modules | Starts the load test with network faults of [network-fault-test.md](network-fault-test.md) |
| `soak` | The routes with retries forever | Starts the soak test of [load-test.md](load-test.md): constant traffic with a burst each 15 minutes |
| `failures` | The routes with retries forever | Starts the failure test of [load-test.md](load-test.md). It kills, pauses and restarts the brokers, the bridge and its database in the VM. |
| `api-load` | The routes with retries forever, the test users `ada`, `otto` and `vera`, the routes in the database, and Keycloak on the broker host | Starts 20 minutes of traffic. After the start of the traffic, the API load test sends web UI requests, bearer token requests and configuration changes for 15 minutes. |
| `rhel-cis` | A copy of the release in `/var/lib/omb-testlab/release` on the bridge host. No bridge and no brokers. | Starts the VM test of the role (`e2e/rhel-vm-test.sh`) with SELinux and the CIS Level 2 scan, and copies the results to your computer |

The load test scenarios are `network-fault`, `soak`, `failures` and `api-load`. For each of them, the
installer adds a `sudo` rule on the bridge host for the helper, `systemctl` and `journalctl`. It sets chrony to correct the clock
immediately after a pause of the VM. The load test stops when the clock of the VM is wrong by more
than 2 s.

The scenario `network-fault` has three modes:

| Mode | Length | Faults |
|---|---|---|
| `check` (default) | 20 minutes | One delay, one cut and one flap |
| `check-basic` | 20 minutes | One cut, one reject and one flap. Use it on a bridge host without tc netem. |
| `full` | 12 hours | About 30 faults, seed 7 |

The scenario `soak` has the modes `check` (10 minutes), `hour` (60 minutes, default) and `long`
(8 hours). The scenario `failures` has one mode `full` (47 minutes) with the plan
`dev/testlab/plans/failures-vm.txt`. This plan is the plan `dev/loadtest/failures-all.txt`, but it
kills the database `omb-postgres` in the VM, not the `postgres` container on the broker host.

Show the scenarios with:

```sh
python3 dev/testlab/testlab.py list
```

## What the installer does

| Command | Steps |
|---|---|
| `install <scenario>` | Removes the old installation of the bridge, starts the brokers, creates the shares and queues, empties them, installs the release and sends one file through each pair |
| `upgrade` | Does `install` again for the installed scenario, with the newest release |
| `run <scenario> [<mode>]` | Starts the test of the installed scenario |
| `status` | Shows the installed version, scenario and profile, and the load tests that run. It changes nothing. |
| `cleanup` | Stops the bridge, empties the shares, the `.done` folders and the queues, deletes the database and starts the bridge again |
| `uninstall` | Removes the bridge and the brokers. With `--bridge-only`, the brokers stay. |

The installer writes the installed version, scenario and profile into
`/var/lib/omb-testlab/state.json` on the bridge host. `install` compares this file with the
version, scenario and profile of the command:

- If all three are the same, the installer keeps the installation. It starts the bridge and does
  the check.
- If one of them is different, or the file is missing, the installer removes the old installation
  and installs again.
- `--reinstall` removes and installs also when nothing is different.

The default version is the newest release tag. Use `--version 0.3.9` for a different release. The
installer uses the Ansible collection and the test variables of the release tag. It does not use
the collection that `ansible-galaxy` installed on a host. Thus an old copy of the collection has no
effect.

The removal does these steps in this sequence:

1. It stops `omb.service`, the database, the backup timer, `omb-network.service` and
   `omb-postgres-volume.service`.
2. It removes the containers, the Podman network, the database volume and the Podman secrets.
3. It removes all faults, the Quadlet units, `/etc/omb`, the backups, the fault helper, its
   `sudo` rule and the state file.
4. It removes the image of the old version.

Thus the next start creates the network and the database volume again, also after a manual
`podman network rm omb`.

`install`, `upgrade`, `cleanup`, `uninstall` and `run` do not start while a load test runs on the
broker host. The installer looks for each process of `dev/loadtest/loadtest.py`, also for a run
that you started without the installer. To continue during a run, add `--force`. The command then changes the
setup of the run, and the results of the run are not valid.

## Prerequisites

On the computer that runs the installer (the Mac or a Linux computer):

- A checkout of the repository with the release tags (`git fetch --tags`).
- Python 3.9 or later with PyYAML, and Ansible with the collections `containers.podman` and
  `ansible.posix`. The Ansible package of Homebrew or of pip has these collections:

```sh
brew install ansible
python3 -m pip install pyyaml
```

- For a broker host `local`: Docker (Docker Desktop on a Mac) and the packages of the load test:

```sh
python3 -m pip install smbprotocol matplotlib requests
```

On the bridge host:

- Rocky Linux 9 or RHEL 9, for example the CIS Level 2 VM of [rhel-vm.md](rhel-vm.md).
- An SSH key login from the computer that runs the installer.
- Your user can use `sudo`. The installer asks one time for the password.

On a broker VM (only for the profile `broker-vm`):

- Linux on x86-64 with Docker Engine and the plugin `docker compose`. IBM MQ and SQL Server have
  no image for ARM.
- Python 3.9 or later with the packages of the load test, and `git`.
- An SSH key login from the computer that runs the installer.
- For the scenario `network-fault`: an SSH key login from the broker VM to the bridge VM. The load
  test runs on the broker VM and starts the faults over SSH.

## Make the profile

A profile is a YAML file. The installer looks for `--profile <name>` in this sequence:

1. `~/.omb-testlab/<name>.yml`
2. `dev/testlab/profiles/<name>.yml`

Without `--profile`, the name is `default`, or the value of `OMB_TESTLAB_PROFILE`. Copy an example
profile to `~/.omb-testlab/default.yml` and change the values:

| Example | Bridge host | Broker host |
|---|---|---|
| [mac-utm.yml](../../dev/testlab/profiles/mac-utm.yml) | UTM VM on the Mac, over SSH | Docker Desktop on the Mac |
| [broker-vm.yml](../../dev/testlab/profiles/broker-vm.yml) | VM over SSH, for example in VMware | A second Linux VM with Docker, over SSH |
| [container.yml](../../dev/testlab/profiles/container.yml) | Rocky Linux 9 container of `dev/netfault/container-vm.sh` | Docker on the same computer |

These are the keys of a profile:

| Key | Value |
|---|---|
| `bridge.ssh` | The SSH name of the bridge VM in `~/.ssh/config` |
| `bridge.container` | The name of a container in place of the VM (not with `bridge.ssh`) |
| `bridge.address` | The address of the bridge VM. The load test reads the health and the metrics of the bridge from it. |
| `bridge.become` | `ask`: the installer asks for the `sudo` password. `none`: no password (default for a container). |
| `bridge.ssh-from-brokers` | The SSH target of the bridge VM for the load test on a broker VM. Default: `bridge.address`. |
| `brokers.host` | `local`: Docker on the computer that runs the installer |
| `brokers.ssh` | The SSH name of a broker VM (not with `brokers.host`) |
| `brokers.address` | The address of the broker host for the bridge VM |
| `brokers.dir` | The folder on the broker VM for the files of the checkout and the results. Default: `omb-testlab`. |
| `ansible-vars` | More variables for the role `omb_rhel` or the playbook `dev/testlab/bridge.yml` |

Before each command on a broker VM, the installer copies the files of your checkout to
`brokers.dir`. Thus the broker VM needs no checkout of its own.

## Install a scenario

1. **On your computer:** make sure that SSH to the bridge host works without a password:

```sh
ssh omb-vm true
```

2. **On your computer:** install the scenario. Use the name of your profile:

```sh
python3 dev/testlab/testlab.py --profile default install network-fault
```

   The installer shows each step. At the end, it shows `PASS` for each pair and
   `installed: scenario network-fault, version <version>`.

3. **On your computer:** do the check run of 20 minutes:

```sh
python3 dev/testlab/testlab.py --profile default run network-fault check
```

   The report is in `target/loadtest/network-check-<date>-<time>/report.md` on the broker host.

4. **On your computer:** start the 12-hour run:

```sh
python3 dev/testlab/testlab.py --profile default run network-fault full
```

With a broker host `local`, the run stays in the foreground. On a Mac, `caffeinate` keeps the
Mac awake. With a broker VM, the run continues in the background on the broker VM. Its log is in
`target/testlab/network-12h.log` in `brokers.dir`. Use `status` to see if the run continues.
After the run, copy the results to your computer:

```sh
scp -r omb-brokers:omb-testlab/target/loadtest target/loadtest-broker-vm
```

## Do the VM test of the role

The scenario `rhel-cis` does procedure 2 of [rhel-vm.md](rhel-vm.md) from your computer. The VM
test installs its own bridge and broker on the bridge host. Thus the installer first removes the
test lab installation.

1. **In the VM:** install Ansible for your user. The VM test uses it:

```sh
python3.12 -m pip install --user ansible
```

2. **On your computer:** copy the release to the VM, then start the test. `sudo` in the VM asks for
   your password:

```sh
python3 dev/testlab/testlab.py --profile default install rhel-cis
python3 dev/testlab/testlab.py --profile default run rhel-cis
```

The test shows `All <n> end-to-end checks passed.` at the end. The installer copies `e2e-cis.log`
and `cis-results/` to `target/testlab/<profile>/rhel-cis-<version>/`. `cleanup` does not apply to
this scenario. To do a load test again, install the other scenario. The installer then removes the
bridge and the broker of the VM test.

## Do the API load test

The scenario `api-load` does the API load test of [load-test.md](load-test.md) with the bridge in
the VM. Keycloak runs on the broker host. The bridge VM and the load test both get the tokens from
`http://<brokers.address>:8180`. Thus the issuer in the tokens is the issuer that the bridge expects.
The bridge VM must reach port 8180 of the broker host.

**On your computer:**

```sh
python3 dev/testlab/testlab.py --profile default install api-load
python3 dev/testlab/testlab.py --profile default run api-load
```

The routes retry forever. Thus the outage of IBM MQ in the API load test gives no dead letters, and
the resend step finds none. The installer starts the compose profile `keycloak`. The bridge reads the routes into its database
as version 1. The API load test changes the configuration. Thus do `cleanup` before the next run.
The results of the requests are in `target/testlab/api-requests` in the folder of the brokers. The
report of the traffic is in `target/loadtest`.

## Update to a new release

**On your computer:** after a new release, get the tags and install the newest release:

```sh
git pull --tags
python3 dev/testlab/testlab.py --profile default upgrade
```

The installer removes the old version, empties the shares and queues, deletes the database and
installs the new version.

## Clean up between runs

**On your computer:** remove the files and messages of the last run, and start with an empty
database:

```sh
python3 dev/testlab/testlab.py --profile default cleanup
```

The results of the load tests in `target/loadtest/` stay.

## Remove the test lab

**On your computer:** remove the bridge and the brokers:

```sh
python3 dev/testlab/testlab.py --profile default uninstall
```

The command also removes the `sudo` rule of the fault helper. Thus the bridge VM agrees with the CIS
rule for `sudo` authentication again.

## Problems

| Message | Cause and correction |
|---|---|
| `a load test runs on the broker host` | A load test runs. Wait until it ends. To stop it, push Ctrl-C in its window, or stop its process. |
| `no release tags found` or `no release <version>` | Your checkout has no tags. Run `git fetch --tags`. |
| `the scenario needs 0.3.8 or later` | The release has no test variables. Use 0.3.8 or later. |
| `netem: missing` after the installation | The VM restarted, and the kernel still has no tc netem. Run `sudo dnf -y update` in the VM, then `install --reinstall`. |
| `FAIL DPCU<n>` after the installation | The file did not come back. Look at the log of the bridge with `ssh omb-vm sudo journalctl -u omb.service -n 100`. |

## Tests

The tests are in `dev/testlab/tests` (T-260 to T-268, T-271 to T-275 and T-277 in the [test catalog](test-catalog.md)). The live
checks are T-269, T-270 and T-276. The tests
need Python, PyYAML and bash. The lint test also needs ansible-lint:

```sh
python3 -m unittest discover -s dev/testlab/tests
```
