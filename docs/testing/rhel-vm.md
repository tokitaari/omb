# RHEL end-to-end test in a CIS Level 2 VM with SELinux enforcing

## Purpose

The script `e2e/rhel-quadlet-e2e.sh` tests the Ansible role `omb_rhel`. Usually, it uses a
systemd container as the target host. SELinux cannot be enforcing in a container. Thus, you must
do the SELinux test on a real RHEL 9, Rocky Linux 9 or AlmaLinux 9 machine.

The best test host is a hardened server. The kickstart file `e2e/rhel/rocky9-cis-l2.ks` installs
Rocky Linux 9 with these settings:

- The CIS Level 2 Server profile of the SCAP Security Guide. The installation applies the profile
  at the end, with `oscap`. The log is in `/root/cis-install.log`.
- SELinux in enforcing mode and firewalld on.
- The separate file systems that CIS requires, with the CIS mount options (`nodev`, `nosuid`,
  `noexec`).
- 10 GB for the audit log. CIS Level 2 stops the system when the audit log is full.
- Git and Python 3.12 for the test.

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
- T-205: CIS checks. The script scans the CIS Level 2 Server profile before and after the test.
  The role must not break a rule that passed before. The scan uses the tailoring file
  `e2e/rhel/cis-tailoring.xml`. This file turns off the rules that a Podman host must waive, with
  the reason for each rule. The script does T-205 only when OpenSCAP and the SCAP Security Guide
  are installed. The kickstart file installs them.

```mermaid
flowchart LR
    ks["Procedure 1:<br/>kickstart install,<br/>CIS Level 2 applied"] --> snap["Copy of the clean VM<br/>(procedure 4)"]
    snap --> scan1["Procedure 2:<br/>CIS scan before"]
    scan1 --> role["Role omb_rhel<br/>and checks T-180 to T-186,<br/>T-200, T-203"]
    role --> scan2["CIS scan after"]
    scan2 --> cmp{"Rule broken<br/>by the role?"}
    cmp -- "no" --> ok(["All checks passed"])
    cmp -- "yes" --> cause["Procedure 3:<br/>find the cause"]
```

## Requirements

- A VM with hardware virtualization. A fully emulated VM (QEMU without KVM or without the macOS
  Hypervisor framework) is too slow. The health probe of the bridge must reply in 10 seconds.
- A disk of 60 GB. The CIS file systems need approximately 40 GB. UTM uses only the space that the
  VM writes.
- Internet access in the VM. The installer downloads the packages from `dl.rockylinux.org`. The
  script downloads the published images (`ghcr.io/tokitaari/omb`, RabbitMQ, PostgreSQL and
  `registry:3`).
- A checkout of a release tag. The script uses the version in `pom.xml` as the image version.

The test takes approximately 20 to 30 minutes. Each CIS scan takes some minutes.

## Procedure 1: Make the VM (Mac with Apple silicon, UTM)

1. Install UTM. Get it from <https://mac.getutm.app> or from the Mac App Store.
2. Download the Rocky Linux 9 **ARM64 (aarch64) Boot ISO** from
   <https://rockylinux.org/download>.
   - On an Intel Mac or on a PC, use the x86_64 ISO.
   - The Minimal ISO and the DVD ISO also operate. The kickstart file installs the packages from
     the internet.
3. In UTM, select **Create a New Virtual Machine**.
4. Select **Virtualize**, then **Linux**.
5. Select the ISO file.
6. Set the memory to 4 GB or more.
7. Set the CPU cores to 2 or more.
8. Set the disk size to 60 GB.
9. Keep the network mode **Shared Network**.
10. Start the VM.
11. In the boot menu, select **Install Rocky Linux 9**. Do not push Enter. Push `e`.
12. Find the line that starts with `linux`. Go to the end of this line. Type a space and this text.
    Replace `0.3.10` with the release that you want to test:

    ```text
    inst.ks=https://raw.githubusercontent.com/tokitaari/omb/0.3.10/e2e/rhel/rocky9-cis-l2.ks console=tty0
    ```

    - The path contains `e2e/rhel/`. The file name contains `cis-l2`: a lowercase L, then the
      number 2.
    - `console=tty0` shows the installer in the UTM window. Without it, the window shows only a
      cursor, because Linux on ARM64 sends its messages to the serial port.
13. Compare the text on the screen with the text in step 12. Then push Ctrl-X to start the
    installer.
    - If the screen shows `failed to fetch kickstart` and `404`, the URL is not correct. Restart
      the VM and do steps 11 to 13 again.
14. Wait for the **Installation Summary** screen. The installer stops there because the kickstart
    file contains no user and no password.
15. Select **User Creation**. Make the user `admin`. Select **Make this user administrator**.
    Use a password of 15 or more characters. Select **Done**. SSH accepts only administrators
    (group `wheel`).
16. Select **Begin Installation**. At the end, the installation applies the CIS profile. This
    step takes some minutes. Then the VM restarts.
17. When the VM restarts, stop the VM. In UTM, remove the ISO from the CD drive of the VM.
18. Start the VM.
19. Log in on the console of the VM as `admin`.

## Procedure 2: Do the test in the VM

1. Make sure that SELinux is enforcing. The command must show `Enforcing`:

   ```sh
   getenforce
   ```

2. Make sure that the CIS file systems are mounted. The command must show one line for each of
   `/tmp`, `/var`, `/var/tmp`, `/var/log` and `/var/log/audit`, with the mount options:

   ```sh
   for d in /tmp /var /var/tmp /var/log /var/log/audit; do findmnt -n -o TARGET,OPTIONS "$d"; done
   ```

3. Install Ansible as your user. Do not use `sudo`:

   ```sh
   python3.12 -m pip install ansible
   ```

4. Get the release. Replace `0.3.10` with the release that you want to test:

   ```sh
   git clone --branch 0.3.10 https://github.com/tokitaari/omb.git
   cd omb
   ```

5. Start the test:

   ```sh
   sudo e2e/rhel-vm-test.sh
   ```

   The script `e2e/rhel-vm-test.sh` does these steps:
   - It uses the Ansible that you installed in step 3 (in `~/.local`).
   - It starts `e2e/rhel-quadlet-e2e.sh` as root with `TARGET=local` and `CIS_SCAN=1`.
   - It writes the output to the file `e2e-cis.log`.
   - It makes your user the owner of `e2e-cis.log` and the folder `cis-results`.

6. Read the result.
   - Each check that passes shows a line that starts with `PASS:`.
   - When all checks pass, the test shows `All 10 end-to-end checks passed.` The last line shows
     the path of the log file.
   - The T-203 line shows the operating system, for example
     `PASS: T-203 Rocky Linux release 9.x ..., SELinux Enforcing: ...`.
   - The T-205 line shows that the role broke no CIS rule.
   - The CIS results are in the folder `cis-results`. Open `cis-results/after.html` in a browser
     to see the CIS score.

7. To copy the log and the CIS results to the Mac, use `scp` on the Mac.

## Procedure 3: Find the cause of a failure

When a check fails, the script shows a line that starts with `FAIL:` and stops. It does not
remove the containers or the files. Use these commands to examine the problem:

```sh
sudo ausearch -m AVC,USER_AVC,SELINUX_ERR -ts recent -i
sudo python3 e2e/rhel/cis-compare.py cis-results/before.xml cis-results/after.xml
sudo systemctl status omb.service omb-postgres.service
sudo journalctl -u omb.service --no-pager -n 100
sudo podman ps -a
```

When T-205 fails, the script shows a line `BROKEN:` for each CIS rule that the role broke. Find
the rule in `cis-results/after.html`. Then do one of these steps:

- Change the role, so that the rule passes.
- If the host must waive the rule, add the rule to `e2e/rhel/cis-tailoring.xml`. Write the reason
  in a comment before the rule. A reviewer must accept the reason.

To scan the CIS profile with the tailoring file without the test, use this command:

```sh
sudo oscap xccdf eval --tailoring-file e2e/rhel/cis-tailoring.xml --profile xccdf_omb_profile_cis_podman --report cis-report.html /usr/share/xml/scap/ssg/content/ssg-rl9-ds.xml
```

## Procedure 4: Clean up

The test installs Podman, firewalld rules and the systemd units of the bridge in the VM. The
second run of the playbook in the test expects a host that the first run prepared. Thus, use a
clean VM for each test:

1. Before procedure 2, make a copy of the clean VM. In UTM, right-click the VM and select
   **Clone**.
2. Do the test in the copy.
3. After the test, delete the copy.
