# Network fault test

This guide tells you how to do a long load test with network faults. The bridge runs in a Rocky
Linux 9 VM. The brokers and Samba of the DPCU loopback setup run in Docker on the Mac. A helper in
the VM makes the network between the bridge and the brokers slow, lossy, flapping or cut. A
random timetable gives the faults. The test sends traffic and makes a report at the end.

The test checks the same conditions as the load test (see [load-test.md](load-test.md)):

- **No loss**: each message arrives.
- **No duplicates**: each message arrives only one time.
- **Order**: the messages of a pair arrive in the sequence in which the test sent them.
- **No damage**: the content of each message is the same as the content that the test sent.

It also measures the recovery time after each fault and records the warnings and errors of the
bridge. The test catalog has the results (T-233 to T-240).

The test lab installer can do the preparation, the runs, the updates and the cleanup with one
command for each step (see [testlab.md](testlab.md)). This guide shows the manual steps.

## How the test works

| Part | Where it runs |
|---|---|
| The bridge and its PostgreSQL, installed with the Ansible role `omb_rhel` | The Rocky Linux 9 VM in UTM |
| IBM MQ, RabbitMQ, the Service Bus emulator and Samba | Docker on the Mac |
| The load test `dev/loadtest/loadtest.py` | The Mac |
| The fault helper `omb-netfault` | The VM. The load test starts it over SSH |

The helper `dev/netfault/omb-netfault.sh` gives each link its own queue in the VM:

| Link | Port on the Mac | Pair |
|---|---|---|
| `ibmmq` | 1414 | DPCU1 |
| `rabbitmq` | 5672 | DPCU2 |
| `servicebus` | 5673 | DPCU3 |
| `samba` | 1445 | all pairs |

A fault acts on one link or on all links (`all`). SSH and all other traffic do not change. These
are the faults:

| Fault | What the helper does | Values |
|---|---|---|
| `delay` | tc netem delays the packets from the VM. The round trip gets this delay. | `delay=250ms`, optional `jitter=50ms` |
| `loss` | tc netem drops packets in each direction. | `loss=5%` |
| `rate` | tc netem limits the bandwidth in each direction. | `rate=512kbit` or `rate=2mbit` |
| `flap` | The link goes down and up in turns. | `down=10s up=30s` |
| `cut` | nftables drops all packets, as a broken cable does. | none |
| `reject` | nftables refuses all packets with a TCP reset, as a firewall does. | none |

Each fault ends by itself after its length plus 60 seconds. Thus, if the Mac stops the test or
goes to sleep, the VM does not stay cut off.

The timetable generator `dev/loadtest/faultplan.py` makes about 30 faults in 12 hours:

| Fault | Strength | Length | Number |
|---|---|---|---|
| `delay` | 50 to 500 ms, jitter 10 to 30 % | 2 to 20 minutes | 6 |
| `loss` | 1 to 10 % | 2 to 15 minutes | 5 |
| `rate` | 256 kbit/s to 2 Mbit/s | 5 to 20 minutes | 3 |
| `flap` | down 5 to 30 s, up 10 to 60 s | 3 to 10 minutes | 4 |
| `cut` | 100 % | 1 to 15 minutes | 6 |
| `reject` | 100 % | 1 to 5 minutes | 2 |
| Broker restart (`kill` or `restart`) | RabbitMQ, IBM MQ, Service Bus or Samba | 30 s to 2 minutes | 3 |
| Bridge restart (`restart omb`) | `systemctl restart omb.service` | until it is ready | 1 |

These are the rules of the timetable:

- The first 30 minutes have no fault. They show the normal latency.
- The last 60 minutes have no fault. They show the full recovery.
- Between two faults, the network is healthy for at least 10 minutes.
- About one network fault in five hits all links.
- There are 8 to 12 bursts of 100 to 500 messages for each pair. Two or three bursts fall into a
  fault.
- The same seed gives the same timetable.

## Prerequisites

- A Mac with Apple silicon and 16 GB of memory or more.
- Docker Desktop with 8 GB of memory for its VM.
- UTM with the CIS Level 2 Rocky Linux 9 VM of [rhel-vm.md](rhel-vm.md). Use a clone of the VM.
  Give the clone 4 GB of memory and 2 CPUs.
- On the Mac: a checkout of the repository, Python 3.9 or later and the packages of the load test:

```sh
python3 -m pip install smbprotocol matplotlib requests
```

## Where you do each step

You type the commands on two hosts. Each step tells the host:

- **On the Mac**: in Terminal, in the folder of the repository checkout on the Mac.
- **In the VM**: in the UTM console or in an SSH session, in the folder of the repository
  checkout in the VM.

During the runs, you type commands only on the Mac. The load test on the Mac connects to the VM
over SSH. It starts and stops the faults, restarts the bridge and copies the log of the bridge.

Do the preparation in this sequence:

| Step | Host |
|---|---|
| [Prepare the VM](#prepare-the-vm), steps 1 to 4 | In the VM |
| [Prepare the Mac](#prepare-the-mac), step 1 (start the brokers) | On the Mac |
| [Prepare the VM](#prepare-the-vm), steps 5 to 7 | In the VM |
| [Prepare the Mac](#prepare-the-mac), steps 2 to 4 | On the Mac |
| [Make the timetable](#make-the-timetable), [the check run](#do-a-short-check-run), [the 12-hour run](#do-the-12-hour-run) and [the results](#read-the-results) | On the Mac |
| [Clean up](#clean-up) | In the VM |

## Prepare the VM

Do these steps in the VM, in a checkout of the repository.

1. **In the VM:** install the tools and the kernel modules of tc netem. Then restart the VM:

```sh
sudo dnf -y update
sudo dnf -y install kernel-modules-extra iproute-tc nftables
sudo reboot
```

2. **In the VM:** install the fault helper and give it the address of the Mac. In UTM (shared
   network), the Mac is `192.168.64.1`. `sudo` on Rocky Linux does not find commands in
   `/usr/local/sbin`, thus this guide and the load test use the full path:

```sh
sudo install -m 0755 dev/netfault/omb-netfault.sh /usr/local/sbin/omb-netfault
echo 'OMB_NETFAULT_HOST=192.168.64.1' | sudo tee /etc/omb-netfault.conf
```

3. **In the VM:** run the live tests of the helper. All tests must pass, also the tests of `delay`
   and `loss`:

```sh
sudo OMB_NETFAULT_LIVE=1 python3 -m unittest discover -s dev/netfault/tests -v
sudo /usr/local/sbin/omb-netfault check
```

   The command `omb-netfault check` shows `netem: ok`. If it shows `netem: missing`, the kernel
   modules do not agree with the kernel. Do step 1 again.

4. **In the VM:** install Ansible for your user, and install the collection from the checkout:

```sh
python3.12 -m pip install --user ansible
ansible-galaxy collection install --force ./deploy/ansible
```

5. **In the VM:** install the bridge with the variables of the network fault test:

```sh
printf 'omb:\n  hosts:\n    localhost:\n      ansible_connection: local\n' > inventory.yml
ansible-playbook -i inventory.yml deploy/ansible/playbooks/rhel.yml \
  -e @dev/netfault/omb-vm-vars.yml --ask-become-pass
```

   If the version of the checkout is not released yet, add `-e omb_version=<last release>`. Start
   the brokers on the Mac before this step ([Prepare the Mac](#prepare-the-mac), step 1).

6. **In the VM:** let the load test use `sudo` without a password for the helper, `systemctl` and `journalctl`.
   Replace `<user>` with your user:

```sh
echo '<user> ALL=(root) NOPASSWD: /usr/local/sbin/omb-netfault, /usr/bin/systemctl, /usr/bin/journalctl' \
  | sudo tee /etc/sudoers.d/omb-netfault
sudo chmod 0440 /etc/sudoers.d/omb-netfault
```

   This setting breaks the CIS rule for `sudo` authentication. Remove the file after the test.

7. **In the VM:** let chrony correct the clock immediately after each pause of the VM. When the Mac
   sleeps, UTM stops the VM, and the clock of the VM falls behind. By default, chrony then corrects
   the clock slowly, over many hours:

```sh
sudo sed -i 's/^makestep .*/makestep 1 -1/' /etc/chrony.conf
sudo systemctl restart chronyd
sudo chronyc makestep
timedatectl | grep synchronized
```

   After one or two minutes, the last command shows `System clock synchronized: yes`. Before each
   run, the load test compares the clock of the VM with the Mac. It stops when the difference is
   more than 2 s.

## Prepare the Mac

Do these steps on the Mac, in a checkout of the repository.

1. **On the Mac:** start the containers with the load test override, and create the shares and queues:

```sh
docker compose -f docker-compose.yml -f dev/loadtest/compose.loadtest.yml --profile servicebus up -d
dev/loopback-setup.sh
```

2. **On the Mac:** add the VM to `~/.ssh/config`. Replace the address with the address of the VM:

```text
Host omb-vm
  HostName 192.168.64.5
  User <user>
```

3. **On the Mac:** copy your SSH key to the VM, and make sure that SSH works without a password:

```sh
ssh-copy-id omb-vm
ssh omb-vm sudo /usr/local/sbin/omb-netfault status
```

4. **On the Mac:** make sure that the bridge in the VM is ready. Port 8081 must show `UP`:

```sh
curl http://192.168.64.5:8081/actuator/health/readiness
```

   If the bridge started before the brokers, restart it. Also on the Mac: `ssh omb-vm sudo systemctl restart omb.service`.

In all commands of this guide, replace `192.168.64.5` with the address of your VM. Use the same
address as in `~/.ssh/config`.

## Make the timetable

**On the Mac:** make a timetable for 12 hours. The file stays on the Mac. Read it before the run.
You can change the lines:

```sh
python3 dev/loadtest/faultplan.py --duration 12h --seed 7 > target/network-12h-plan.txt
```

The timetable has no faults in the first 30 minutes and in the last 60 minutes. A gap of at
least 10 minutes separates two faults. Example of the first hours:

```mermaid
gantt
    title Example of a 12-hour timetable (the first 3 hours)
    dateFormat HH:mm
    axisFormat %H:%M
    section Traffic
    Constant traffic (1.16 msg/s)   :active, 00:00, 3h
    section Faults
    No faults (baseline)            :done, 00:00, 30m
    delay link-rabbitmq             :crit, 00:41, 8m
    cut link-ibmmq                  :crit, 01:12, 4m
    flap link-samba                 :crit, 01:47, 10m
    restart rabbitmq                :crit, 02:30, 1m
    section Bursts
    burst 300                       :milestone, 00:55, 0m
    burst 200                       :milestone, 02:05, 0m
```

After the traffic, the test waits until all messages arrived. This is the drain.

Each line has one step: `<at> <action> <target> [<length>] [<name>=<value> ...]`. A burst line is
`<at> burst all <messages for each pair>`. Use `--help` to see the options, for example `--mix`
for a different number of faults.

## Do a short check run

**On the Mac:** do a check run of 20 minutes before the long run. It shows if SSH, the helper and
the bridge work. `--vm omb-vm` is the SSH name from [Prepare the Mac](#prepare-the-mac), step 2:

```sh
python3 dev/loadtest/faultplan.py --duration 20m --seed 1 --mix delay=1,cut=1,flap=1 \
  --baseline 3m --quiet-end 5m --min-gap 2m --bursts 1 --max-length 2m > target/network-check-plan.txt
python3 dev/loadtest/loadtest.py --name network-check --duration 20m --burst-every 0 \
  --failures target/network-check-plan.txt --vm omb-vm --bridge-url http://192.168.64.5:8081
```

The exit code is 0 if all messages arrived one time, complete and in order. Look at the report on
the Mac in `target/loadtest/network-check-<date>-<time>/report.md`.

## Do the 12-hour run

1. **On the Mac:** connect the Mac to power. Stop the automatic macOS updates for this night.
2. **On the Mac:** start the run. `caffeinate` keeps the Mac awake:

```sh
caffeinate -dimsu python3 dev/loadtest/loadtest.py --name network-12h --duration 12h --burst-every 0 \
  --failures target/network-12h-plan.txt --vm omb-vm --bridge-url http://192.168.64.5:8081
```

`--burst-every 0` stops the fixed bursts, because the timetable has its own bursts. After the
traffic, the test waits until all messages arrived (at most 30 minutes, `--drain-max`).

To stop the run, push Ctrl-C in the Terminal window of the run on the Mac. The test removes all faults. The report then uses the data until the
stop.

## Read the results

**On the Mac:** the test writes the results into `target/loadtest/network-12h-<date>-<time>/` on the
Mac. It copies the log of the bridge from the VM into this folder:

| File | Content |
|---|---|
| `report.md` | The result, the fault table, the recovery per pair and fault, the warnings and errors of the bridge, and the graphs |
| `summary.json` | Loss, duplicates, order, damage and latency for each pair |
| `faults.csv` | Start, end, link and values of each fault |
| `recovery.csv` | The recovery of each pair after each fault |
| `omb-journal.log` | The log of the bridge in the VM |
| `*.png` | Throughput, latency, backlog, memory, containers and dead letters. Each network fault is a band. |

The recovery is the time from the end of a fault until all messages that the test sent up to the
end arrived. The report marks a recovery of more than 2 minutes as **slow**. It marks a fault with
a missing message as **incomplete**.

Examples from a run of 60 minutes in a container. A red band is a network fault:

![Latency graph with network fault bands](../images/report-network-latency.png)

![Recovery table of the network fault test](../images/report-network-recovery.png)

If the run stops before its end, run the report again on the Mac. It makes the summary from the files of the
run:

```sh
python3 dev/loadtest/report.py target/loadtest/network-12h-<date>-<time>
```

## Clean up

**In the VM:** after the last run, remove the faults and the `sudo` setting:

```sh
sudo /usr/local/sbin/omb-netfault teardown
sudo rm /etc/sudoers.d/omb-netfault
```

## Short run in a container

This section is not part of the test on the Mac. Without a VM, a Rocky Linux 9 container can
stand in for the VM. The script
`dev/netfault/container-vm.sh` starts the container with systemd and Podman. It installs the
bridge in it with the role. A container is not a VM: SELinux is not enforcing. The faults `delay`,
`loss` and `rate` work only when the kernel of the Docker host has the module `sch_netem`:

```sh
docker build -t omb-e2e/rocky9 -f e2e/rhel/Dockerfile.rocky9 e2e/rhel
docker build -t omb-e2e/rocky9-netfault -f dev/netfault/Dockerfile.rocky9 dev/netfault
dev/netfault/container-vm.sh
python3 dev/loadtest/loadtest.py --name network-60m --duration 60m --burst-every 0 \
  --failures dev/netfault/plan-container-60m.txt --fault-cmd "docker exec omb-vm" \
  --bridge-url http://<address of omb-vm>:8081
```

The plan `dev/netfault/plan-container-60m.txt` has only cut, reject, flap, a broker kill and a
restart of the bridge.

## Reference: the fault helper

```text
omb-netfault setup                                    make the queues, the IFB device and the table
omb-netfault check                                    exit code 1 when the kernel has no netem
omb-netfault apply <link|all> <fault> <seconds> [<name>=<value> ...]
omb-netfault clear <link|all>                         remove the fault of the link
omb-netfault status                                   show the active faults and the queues
omb-netfault teardown                                 remove all faults, queues and the table
```

| Setting | Default | Meaning |
|---|---|---|
| `OMB_NETFAULT_HOST` | `192.168.64.1` | Address of the broker host |
| `OMB_NETFAULT_LINKS` | `ibmmq:1414 rabbitmq:5672 servicebus:5673 samba:1445` | Links as `<name>:<port>` |
| `OMB_NETFAULT_IFACE` | the network card of the route to the host | Network card |
| `OMB_NETFAULT_GRACE` | `60` | Seconds after the length of a fault until it ends by itself |

Put the settings into `/etc/omb-netfault.conf` or give them as environment variables.
