# RHEL end-to-end test in a VM with SELinux enforcing

## Purpose

The script `e2e/rhel-quadlet-e2e.sh` tests the Ansible role `omb_rhel`. Usually, it uses a
systemd container as the target host. SELinux cannot be enforcing in a container. Thus, you must
do the SELinux test on a real RHEL 9, Rocky Linux 9 or AlmaLinux 9 machine.

With `TARGET=local`, the script uses the machine where it runs as the target host. It does these
checks:

- All checks of the container mode (T-180 to T-186 and T-200).
- T-203: SELinux checks. These are the conditions:
  - SELinux is `Enforcing`.
  - The bridge container `omb` and the database container `omb-postgres` have the process label
    `container_t`.
  - The database volume and the configuration folder `/etc/omb` have the label
    `container_file_t`.
  - The audit log has no SELinux denials (`AVC`, `USER_AVC`, `SELINUX_ERR`) during the test.

## Requirements

- A VM with hardware virtualization. A fully emulated VM (QEMU without KVM or without the macOS
  Hypervisor framework) is too slow. The health probe of the bridge must reply in 10 seconds.
- Internet access in the VM. The script downloads the published images (`ghcr.io/tokitaari/omb`,
  RabbitMQ, PostgreSQL and `registry:3`).
- A checkout of a release tag. The script uses the version in `pom.xml` as the image version.

The test takes approximately 10 to 15 minutes.

## Procedure 1: Make the VM (Mac with Apple silicon, UTM)

1. Install UTM. Get it from <https://mac.getutm.app> or from the Mac App Store.
2. Download the Rocky Linux 9 **ARM64 (aarch64) Minimal ISO** from
   <https://rockylinux.org/download>.
   - On an Intel Mac or on a PC, use the x86_64 ISO.
   - You can also use AlmaLinux 9 or RHEL 9. The procedure is the same.
3. In UTM, select **Create a New Virtual Machine**.
4. Select **Virtualize**, then **Linux**.
5. Select the ISO file.
6. Set the memory to 4 GB or more.
7. Set the CPU cores to 2 or more.
8. Set the disk size to 20 GB or more.
9. Keep the network mode **Shared Network**.
10. Start the VM.
11. Install Rocky Linux with the default settings (**Minimal Install**).
12. Make a user. Select **Make this user administrator**.
    - Do not change the SELinux mode. The default mode is enforcing.
    - Do not stop firewalld. On a RHEL server, firewalld runs by default.
13. When the installation is complete, stop the VM.
14. In UTM, remove the ISO from the CD drive of the VM.
15. Start the VM.
16. Log in on the console of the VM.

## Procedure 2: Do the test in the VM

1. Make sure that SELinux is enforcing. The command must show `Enforcing`:

   ```sh
   getenforce
   ```

2. Install git and Ansible:

   ```sh
   sudo dnf -y install git python3.12 python3.12-pip
   sudo python3.12 -m pip install ansible
   ```

3. Get the release. Replace `0.3.3` with the release that you want to test:

   ```sh
   git clone --branch 0.3.3 https://github.com/tokitaari/omb.git
   cd omb
   ```

4. Start the test as root:

   ```sh
   sudo env PATH=/usr/local/bin:$PATH TARGET=local e2e/rhel-quadlet-e2e.sh 2>&1 | tee e2e-selinux.log
   ```

5. Read the result.
   - Each check that passes shows a line that starts with `PASS:`.
   - When all checks pass, the last line is `All 9 end-to-end checks passed.`
   - The T-203 line shows the operating system, for example
     `PASS: T-203 Rocky Linux release 9.x ..., SELinux Enforcing: ...`.

## Procedure 3: Find the cause of a failure

When a check fails, the script shows a line that starts with `FAIL:` and stops. It does not
remove the containers or the files. Use these commands to examine the problem:

```sh
sudo ausearch -m AVC,USER_AVC,SELINUX_ERR -ts recent -i
sudo systemctl status omb.service omb-postgres.service
sudo journalctl -u omb.service --no-pager -n 100
sudo podman ps -a
```

## Procedure 4: Clean up

The test installs Podman, firewalld rules and the systemd units of the bridge in the VM. The
second run of the playbook in the test expects a host that the first run prepared. Thus, use a
clean VM for each test:

1. Before procedure 2, make a copy of the clean VM. In UTM, right-click the VM and select
   **Clone**.
2. Do the test in the copy.
3. After the test, delete the copy.
