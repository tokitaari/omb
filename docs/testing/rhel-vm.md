# RHEL end-to-end test in a VM with SELinux enforcing

`e2e/rhel-quadlet-e2e.sh` normally runs the Ansible role `omb_rhel` against a systemd container.
SELinux cannot be enforcing inside a container, so the SELinux part of the test needs a real
RHEL 9, Rocky Linux 9 or AlmaLinux 9 machine. With `TARGET=local` the script runs on that machine
itself: it applies the role to localhost, runs all checks of the container mode (T-180 to T-186,
T-200) and then T-203:

- SELinux is `Enforcing`.
- The bridge `omb` and its database `omb-postgres` run confined as `container_t`.
- The database volume and the configuration folder `/etc/omb` are labelled `container_file_t`.
- The audit log shows no SELinux denial (`AVC`, `USER_AVC`, `SELINUX_ERR`) from the start of the
  run to its end.

The script pulls the published images (`ghcr.io/tokitaari/omb:<version>`, RabbitMQ, PostgreSQL,
`registry:3`), so run it from a checkout of a release tag. The VM needs internet access. A run
takes about 10 to 15 minutes. The VM needs hardware virtualization: a fully emulated VM (QEMU
without KVM or Hypervisor.framework) is too slow, because the bridge's health probe must answer
within 10 seconds.

## 1. Create the VM (Mac with Apple silicon, UTM)

1. Install UTM from <https://mac.getutm.app> or the Mac App Store.
2. Download the Rocky Linux 9 **ARM64 (aarch64) Minimal ISO** from
   <https://rockylinux.org/download>. On an Intel Mac or a PC take the x86_64 ISO; AlmaLinux 9 or
   RHEL 9 (free developer subscription) work the same way.
3. In UTM: **Create a New Virtual Machine**, **Virtualize**, **Linux**, select the ISO. Give it at
   least 4 GB memory, 2 CPU cores and a 20 GB disk; keep the network on **Shared Network**.
4. Start the VM and install Rocky Linux with the defaults (**Minimal Install**). Create a user and
   tick **Make this user administrator**. SELinux stays enforcing and firewalld runs, as on a
   RHEL server; change neither.
5. After the installation, shut the VM down, remove the ISO from the VM's CD drive in UTM and
   start it again. Log in on the VM's console.

## 2. Run the test in the VM

Check SELinux first; it must print `Enforcing`:

```sh
getenforce
```

Then install git and Ansible, check out the release and run the test as root (replace `0.3.3`
with the release you want to test):

```sh
sudo dnf -y install git python3.12 python3.12-pip
sudo python3.12 -m pip install ansible
git clone --branch 0.3.3 https://github.com/tokitaari/omb.git
cd omb
sudo env PATH=/usr/local/bin:$PATH TARGET=local e2e/rhel-quadlet-e2e.sh 2>&1 | tee e2e-selinux.log
```

The run ends with `All 9 end-to-end checks passed.` and a line per check that starts with
`PASS:`. The T-203 line names the operating system, for example
`PASS: T-203 Rocky Linux release 9.x ..., SELinux Enforcing: ...`.

If a check fails, the script stops with `FAIL:` and keeps everything as it is. Useful commands for
a closer look:

```sh
sudo ausearch -m AVC,USER_AVC,SELINUX_ERR -ts recent -i
sudo systemctl status omb.service omb-postgres.service
sudo journalctl -u omb.service --no-pager -n 100
sudo podman ps -a
```

## 3. Clean up

The run installs Podman, firewalld rules and the bridge's systemd units into the VM, and its
second playbook run expects a host that the first run just set up. For the next release, start
from a fresh VM: clone a clean copy in UTM (right-click the VM, **Clone**) before step 2 and run
the test in the clone, then delete the clone.
