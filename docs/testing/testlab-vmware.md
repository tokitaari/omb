# Test lab in VMware

This guide tells you how to make the VMs of the [test lab installer](testlab.md) in VMware
Fusion, VMware Workstation, ESXi or vSphere. The installer needs only SSH to the VMs. Thus the
steps after the VMs are the same for each hypervisor.

## Select a setup

| Setup | Bridge host | Broker host | The installer runs on |
|---|---|---|---|
| A: VMware Fusion on a Mac | Rocky Linux 9 VM in Fusion | Docker Desktop on the Mac | The Mac |
| B: VMware Workstation on a PC | Rocky Linux 9 VM | Ubuntu 24.04 VM with Docker | The broker VM |
| C: ESXi or vSphere | Rocky Linux 9 VM | Ubuntu 24.04 VM with Docker | The broker VM, or a computer with SSH to the two VMs |

The diagrams show where each part runs.

**Setup A: VMware Fusion on a Mac**

```mermaid
flowchart LR
    macA["Mac: installer and Docker Desktop<br/>(IBM MQ and SQL Server with Rosetta)"] -- SSH --> vmA["Fusion VM, ARM64:<br/>Rocky Linux 9 and the bridge"]
    vmA -- "messages over NAT" --> macA
```

**Setup B: VMware Workstation on a PC**

```mermaid
flowchart LR
    brB["Ubuntu 24.04 VM: installer<br/>and Docker with the brokers"] -- SSH --> vmB["Rocky Linux 9 VM:<br/>the bridge"]
    vmB -- "messages over NAT" --> brB
```

**Setup C: ESXi or vSphere**

```mermaid
flowchart LR
    ctlC["Computer with SSH<br/>(optional)"] -. SSH .-> brC["Ubuntu 24.04 VM:<br/>Docker with the brokers"]
    ctlC -. SSH .-> vmC["Rocky Linux 9 VM:<br/>the bridge"]
    brC -- SSH --> vmC
    vmC -- "messages over the port group" --> brC
```

These are the rules:

- IBM MQ and SQL Server (for the Service Bus emulator) have images for x86-64 only. On a Mac with
  Apple silicon, Fusion runs only ARM64 VMs. Thus in setup A, the brokers stay in Docker Desktop,
  which runs the x86-64 images with Rosetta.
- Ansible does not run on Windows. In setup B, run the installer on the broker VM. You can also use
  WSL on Windows.
- When the installer runs on the broker VM, the broker host is `local`. Thus the profile has no
  `brokers.ssh`, and the load test needs no SSH to the broker VM.

## Make the bridge VM

The bridge VM is the CIS Level 2 Rocky Linux 9 VM of [rhel-vm.md](rhel-vm.md). The kickstart file
works in each hypervisor. Do procedure 1 of that guide, with these differences:

1. Download the Rocky Linux 9 Boot ISO:
   - Setup A on a Mac with Apple silicon: the ARM64 (aarch64) ISO.
   - All other setups: the x86_64 ISO.
2. Make a VM with 4 GB of memory, 2 CPUs and a disk of 60 GB:
   - Fusion: **File** > **New**, then **Install from disc or image**. Select the ISO.
   - Workstation: **File** > **New Virtual Machine**, **Typical**. Select the ISO. Select
     **Linux**, **Rocky Linux 64-bit** or **Red Hat Enterprise Linux 9 64-bit**.
   - ESXi or vSphere: upload the ISO to a datastore. Make a VM with the guest OS **Red Hat
     Enterprise Linux 9 (64-bit)** and connect the ISO to its CD drive.
3. Use the network type **NAT** (Fusion: **Share with my Mac**) for setups A and B. For setup C,
   use a port group that the two VMs and the computer of the installer can reach.
4. In the boot menu, add the kickstart text of step 12 of procedure 1 to the `linux` line:
   - With UEFI, select **Install Rocky Linux 9** and push `e`.
   - With BIOS, select **Install Rocky Linux 9** and push Tab. Add the text to the end of the line
     and push Enter.
   - `console=tty0` is necessary only on ARM64. On x86-64, it has no effect.
5. Do steps 14 to 19 of procedure 1.
6. Optional: install the VMware tools. They show the address of the VM in VMware:

```sh
sudo dnf -y install open-vm-tools
sudo systemctl enable --now vmtoolsd
```

7. Find the address of the VM. Write it down. This is `bridge.address` of the profile:

```sh
ip -4 addr show scope global
```

## Make the broker VM (setups B and C)

1. Download the Ubuntu Server 24.04 LTS ISO for x86_64 (amd64).
2. Make a VM with 8 GB of memory, 4 CPUs and a disk of 60 GB. Use the same network as the bridge
   VM.
3. Install Ubuntu. Select **Install OpenSSH server**. Make a user, for example `tester`.
4. Log in on the broker VM. Install Docker, git, Ansible and the packages of the load test. The
   CI tests the collection with the Ansible of pip. Thus install Ansible with pip, not with apt:

```sh
sudo apt-get update
sudo apt-get -y install docker.io docker-compose-v2 git python3-pip python3-yaml
sudo usermod -aG docker "$USER"
python3 -m pip install --user --break-system-packages ansible smbprotocol matplotlib requests
```

5. Log out and log in again. Then make sure that Docker works without `sudo`:

```sh
docker run --rm hello-world
```

6. Find the address of the broker VM. This is `brokers.address` of the profile:

```sh
ip -4 addr show scope global
```

7. Get the checkout with the release tags:

```sh
git clone https://github.com/tokitaari/omb.git
cd omb
git fetch --tags
```

## Connect the hosts with SSH

The installer and the load test use SSH keys. Do these steps on the computer of the installer.
In setups B and C, this is the broker VM. In setup A, this is the Mac.

1. Make a key, if you have none:

```sh
ssh-keygen -t ed25519
```

2. Add the bridge VM to `~/.ssh/config`. Replace the address:

```text
Host omb-vm
  HostName 192.168.10.11
  User admin
```

3. Copy the key to the bridge VM, and make sure that SSH works without a password:

```sh
ssh-copy-id omb-vm
ssh omb-vm true
```

4. Do this step only when the installer runs on a third computer (setup C). Add the broker VM as
   `omb-brokers`, and copy the key to it. On the broker VM, make a key and copy it
   to the bridge VM. The load test on the broker VM connects to the bridge VM with it.

## Make the profile

Copy the example profile and change the addresses. For setups A and B, and for setup C with the
installer on the broker VM, use `mac-utm.yml`. The broker host is `local`:

```sh
mkdir -p ~/.omb-testlab
cp dev/testlab/profiles/mac-utm.yml ~/.omb-testlab/default.yml
```

| Key | Setup A (Fusion) | Setups B and C (installer on the broker VM) |
|---|---|---|
| `bridge.ssh` | `omb-vm` | `omb-vm` |
| `bridge.address` | The address of the bridge VM | The address of the bridge VM |
| `brokers.host` | `local` | `local` |
| `brokers.address` | The address of the Mac on the NAT network of Fusion | The address of the broker VM |

For setup C with a third computer, copy `broker-vm.yml` instead.

In setup A, use the address of the VMware network adapter of the Mac as the address of the Mac. Do
not use the gateway of the VM. On the VMware NAT network, the gateway of the VM
ends with `.2` and the adapter of the host ends with `.1`. Make sure that the bridge VM can reach
the brokers. Start the brokers first (`install` does it, or `dev/testlab/brokers.sh up`):

```sh
ssh omb-vm 'timeout 3 bash -c "</dev/tcp/<brokers.address>/5672" && echo reachable'
```

If the command does not show `reachable`, a firewall on the Mac or on the broker VM blocks the
ports 1414, 1445, 5672 and 5673.

## Install and run

Continue with [Install a scenario](testlab.md#install-a-scenario) in the guide of the installer.
For a long run in setup A, the Mac must not go to sleep. In setups B and C, the broker VM runs the
load test. Keep the VMs running until the run ends.
