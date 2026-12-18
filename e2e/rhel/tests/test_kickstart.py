"""Tests for the kickstart file of the hardened Rocky Linux 9 test VM (CIS Level 2 Server).

Run: python3 -m unittest discover -s e2e/rhel/tests (needs pykickstart).
See docs/testing/test-catalog.md (T-204).
"""
import os
import re
import unittest

from pykickstart.parser import KickstartParser
from pykickstart.constants import KS_SCRIPT_POST
from pykickstart.version import RHEL9, makeVersion

KICKSTART = os.path.join(os.path.dirname(__file__), "..", "rocky9-cis-l2.ks")
GUIDE = os.path.join(os.path.dirname(__file__), "..", "..", "..", "docs", "testing", "rhel-vm.md")

# CIS Level 2 Server: separate file systems and their mount options.
CIS_MOUNTS = {
    "/home": {"nodev", "nosuid"},
    "/tmp": {"nodev", "nosuid", "noexec"},
    "/var": {"nodev", "nosuid"},
    "/var/tmp": {"nodev", "nosuid", "noexec"},
    "/var/log": {"nodev", "nosuid", "noexec"},
    "/var/log/audit": {"nodev", "nosuid", "noexec"},
}


def text():
    with open(KICKSTART) as f:
        return f.read()


def parse():
    handler = makeVersion(RHEL9)
    parser = KickstartParser(handler, missingIncludeIsFatal=True)
    parser.readKickstartFromString(text())
    return handler


class RockyCisKickstartTest(unittest.TestCase):

    def test_is_valid_for_rhel9(self):
        parse()

    def test_selinux_enforcing_and_firewall_on(self):
        handler = parse()
        self.assertEqual("--enforcing", str(handler.selinux).split()[-1])
        self.assertTrue(handler.firewall.enabled)
        self.assertIn("ssh", handler.firewall.services)

    def test_applies_cis_level2_server_profile_after_installation(self):
        # The installer image of Rocky Linux has no SCAP Security Guide. Thus the OpenSCAP add-on
        # stops with "SCAP Security Guide not found on the system". %post applies the profile.
        self.assertNotRegex(text(), r"(?m)^%addon com_redhat_oscap")
        handler = parse()
        for package in ("openscap-scanner", "scap-security-guide"):
            self.assertIn(package, handler.packages.packageList)
        post = "\n".join(script.script for script in handler.scripts if script.type == KS_SCRIPT_POST)
        self.assertRegex(post, r"oscap xccdf eval --remediate --profile xccdf_org\.ssgproject\.content_profile_cis\b")
        self.assertIn("/usr/share/xml/scap/ssg/content/ssg-rl9-ds.xml", post)

    def test_cis_file_systems_have_the_mount_options(self):
        handler = parse()
        volumes = {lv.mountpoint: lv for lv in handler.logvol.lvList}
        for mountpoint, options in CIS_MOUNTS.items():
            self.assertIn(mountpoint, volumes, mountpoint)
            actual = set((volumes[mountpoint].fsopts or "").split(","))
            self.assertTrue(options <= actual, f"{mountpoint}: {sorted(actual)}")

    def test_boot_has_the_mount_options(self):
        handler = parse()
        boot = next(p for p in handler.partition.partitions if p.mountpoint == "/boot")
        self.assertTrue({"nodev", "nosuid", "noexec"} <= set(boot.fsopts.split(",")), boot.fsopts)

    def test_audit_log_has_space_so_auditd_does_not_halt_the_system(self):
        # CIS Level 2 sets admin_space_left_action = halt.
        handler = parse()
        audit = next(lv for lv in handler.logvol.lvList if lv.mountpoint == "/var/log/audit")
        self.assertGreaterEqual(audit.size, 10240)

    def test_var_has_space_for_the_container_images(self):
        handler = parse()
        var = next(lv for lv in handler.logvol.lvList if lv.mountpoint == "/var")
        self.assertGreaterEqual(var.size, 10240)
        self.assertTrue(var.grow)

    def post(self):
        return "\n".join(script.script for script in parse().scripts if script.type == KS_SCRIPT_POST)

    def test_masks_the_units_that_the_cis_remediation_leaves_on(self):
        # The remediation of oscap leaves bluetooth.service and systemd-journal-remote.socket on
        # (first CIS Level 2 VM run: service_bluetooth_disabled, socket_systemd-journal-remote_disabled).
        post = self.post()
        self.assertRegex(post, r"systemctl mask [^\n]*\bbluetooth\.service\b")
        self.assertRegex(post, r"systemctl mask [^\n]*\bsystemd-journal-remote\.socket\b")
        self.assertLess(post.index("oscap xccdf eval"), post.index("systemctl mask"), "mask after the remediation")

    def test_journald_is_the_only_logger(self):
        # ensure_journald_and_rsyslog_not_active_together: exactly one logging service is active.
        self.assertRegex(self.post(), r"systemctl mask [^\n]*\brsyslog\.service\b")

    def test_ssh_host_keys_get_mode_0600_when_sshd_keygen_makes_them(self):
        # sshd-keygen@.service makes the host keys at the first boot with mode 0640 and group ssh_keys
        # (file_permissions_sshd_private_key). %post runs before the first boot.
        post = self.post()
        self.assertIn("/etc/systemd/system/sshd-keygen@.service.d/", post)
        self.assertRegex(post, r"ExecStartPost=/usr/bin/chmod 0600 /etc/ssh/ssh_host_%i_key\b")

    def test_ssh_allows_only_the_wheel_group(self):
        # sshd_limit_user_access. The guide makes the installer user an administrator (group wheel).
        post = self.post()
        self.assertIn("/etc/ssh/sshd_config.d/", post)
        self.assertRegex(post, r"(?m)^AllowGroups wheel$")
        with open(GUIDE) as f:
            self.assertIn("Make this user administrator", f.read())

    def test_users_from_the_installer_get_a_password_change_date(self):
        # accounts_password_last_change_is_in_past: the installer leaves the date empty (-1).
        self.assertRegex(self.post(), r"chage -d \"\$\(date \+%F\)\"")

    def test_installed_system_uses_the_screen_of_the_vm(self):
        # On ARM64 VMs, Linux uses the serial port as console by default.
        self.assertIn("console=tty0", (parse().bootloader.appendLine or "").split())

    def test_contains_no_passwords(self):
        handler = parse()
        self.assertFalse(handler.rootpw.password, "root password in the file")
        self.assertEqual([], handler.user.userList, "user in the file: create it during installation")
        self.assertFalse(handler.bootloader.password, "boot loader password in the file")

    def test_installs_from_the_rocky_9_repositories(self):
        handler = parse()
        self.assertTrue(handler.url.url.startswith("https://dl.rockylinux.org/pub/rocky/9/BaseOS/"))
        repos = {repo.name: repo.baseurl for repo in handler.repo.repoList}
        self.assertTrue(repos["AppStream"].startswith("https://dl.rockylinux.org/pub/rocky/9/AppStream/"))

    def test_installs_the_tools_for_the_end_to_end_test(self):
        packages = parse().packages.packageList
        for package in ("git-core", "python3.12", "python3.12-pip"):
            self.assertIn(package, packages)


class GuideBootOptionTest(unittest.TestCase):
    """The boot options in docs/testing/rhel-vm.md must find the kickstart file and show the installer."""

    def boot_options(self):
        with open(GUIDE) as f:
            lines = [line.strip() for line in f if "inst.ks=" in line]
        self.assertEqual(1, len(lines), lines)
        return lines[0].split()

    def test_the_kickstart_url_names_the_file_in_the_repository(self):
        url = next(o for o in self.boot_options() if o.startswith("inst.ks=")).split("=", 1)[1]
        match = re.fullmatch(r"https://raw\.githubusercontent\.com/tokitaari/omb/[0-9.]+/(.+)", url)
        self.assertIsNotNone(match, url)
        repo = os.path.join(os.path.dirname(__file__), "..", "..", "..")
        self.assertTrue(os.path.samefile(KICKSTART, os.path.join(repo, match.group(1))), url)

    def test_the_installer_uses_the_screen_of_the_vm(self):
        # On ARM64 VMs, Linux uses the serial port as console by default: the UTM window stays blank.
        self.assertIn("console=tty0", self.boot_options())


if __name__ == "__main__":
    unittest.main()
