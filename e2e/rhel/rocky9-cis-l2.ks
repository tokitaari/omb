# Kickstart file for the hardened Rocky Linux 9 test VM of the omb_rhel role.
#
# The installation applies the CIS Level 2 Server profile of the SCAP Security Guide
# (xccdf_org.ssgproject.content_profile_cis, in %post) and keeps SELinux in enforcing mode.
# The file contains no passwords. The installer stops on the summary screen:
# create the administrator user there. Steps: docs/testing/rhel-vm.md.
#
# Boot option: inst.ks=https://raw.githubusercontent.com/tokitaari/omb/<tag>/e2e/rhel/rocky9-cis-l2.ks
# Tests: e2e/rhel/tests/test_kickstart.py (T-204).

graphical
lang en_US.UTF-8
keyboard --vckeymap=us
timezone Etc/UTC --utc
network --bootproto=dhcp --device=link --activate --onboot=on

url --url=https://dl.rockylinux.org/pub/rocky/9/BaseOS/$basearch/os/
repo --name=AppStream --baseurl=https://dl.rockylinux.org/pub/rocky/9/AppStream/$basearch/os/

selinux --enforcing
# On ARM64 VMs, Linux uses the serial port as console by default: show it on the screen.
bootloader --append="console=tty0"
firewall --enabled --service=ssh
services --enabled=sshd

# CIS Level 2 Server needs separate file systems with these mount options.
# /var holds the container images (/var/lib/containers): it gets the free space.
# CIS Level 2 halts the system when the audit log is full: /var/log/audit gets 10 GB.
# The fixed sizes need about 40 GB. Use a disk of 60 GB.
zerombr
clearpart --all --initlabel
reqpart
part /boot --fstype=xfs --size=1024 --fsoptions="nodev,nosuid,noexec"
part pv.01 --grow --size=1
volgroup vg_root pv.01
logvol /              --vgname=vg_root --name=root        --fstype=xfs --size=8192
logvol /home          --vgname=vg_root --name=home        --fstype=xfs --size=1024 --fsoptions="nodev,nosuid"
logvol /tmp           --vgname=vg_root --name=tmp         --fstype=xfs --size=2048 --fsoptions="nodev,nosuid,noexec"
logvol /var           --vgname=vg_root --name=var         --fstype=xfs --size=10240 --grow --fsoptions="nodev,nosuid"
logvol /var/tmp       --vgname=vg_root --name=vartmp      --fstype=xfs --size=2048 --fsoptions="nodev,nosuid,noexec"
logvol /var/log       --vgname=vg_root --name=varlog      --fstype=xfs --size=2048 --fsoptions="nodev,nosuid,noexec"
logvol /var/log/audit --vgname=vg_root --name=varlogaudit --fstype=xfs --size=10240 --fsoptions="nodev,nosuid,noexec"
logvol swap           --vgname=vg_root --name=swap        --size=2048

%packages
@^minimal-environment
git-core
python3.12
python3.12-pip
openscap-scanner
scap-security-guide
%end

# Apply the CIS Level 2 Server profile to the installed system. The installer image of Rocky Linux
# has no SCAP Security Guide, so the OpenSCAP add-on (%addon com_redhat_oscap) cannot do it.
# The oscap command exits with 2 when some rules still fail, for example rules that need a reboot.
# The scan of the end-to-end test shows the result. The log is in /root/cis-install.log.
%post --log=/root/cis-install.log
oscap xccdf eval --remediate --profile xccdf_org.ssgproject.content_profile_cis \
  --results /root/cis-install-results.xml /usr/share/xml/scap/ssg/content/ssg-rl9-ds.xml
echo "oscap exit code: $?"

# Rules that the remediation leaves open. oscap checks a rule before the remediation of other
# rules runs. Thus it does not see bluetooth and the socket of systemd-journal-remote.
systemctl mask bluetooth.service systemd-journal-remote.socket
# Exactly one logging service: journald (persistent storage from the profile), not rsyslog.
systemctl mask rsyslog.service

# sshd-keygen@.service makes the SSH host keys at the first boot with mode 0640 (group ssh_keys).
mkdir -p /etc/systemd/system/sshd-keygen@.service.d
cat > /etc/systemd/system/sshd-keygen@.service.d/cis-key-mode.conf <<'END'
[Service]
ExecStartPost=/usr/bin/chmod 0600 /etc/ssh/ssh_host_%i_key
END

# Only administrators (group wheel) can log in with SSH. The installer user is an administrator.
cat > /etc/ssh/sshd_config.d/40-cis-allow-groups.conf <<'END'
AllowGroups wheel
END
chmod 0600 /etc/ssh/sshd_config.d/40-cis-allow-groups.conf

# The installer creates the user without a date of the last password change.
for user in $(awk -F: '$2 ~ /^\$/ && $3 == "" {print $1}' /etc/shadow); do
  chage -d "$(date +%F)" "$user"
done
%end

reboot
