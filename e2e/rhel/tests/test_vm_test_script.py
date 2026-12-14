"""Tests for e2e/rhel-vm-test.sh, the one command of the VM test in docs/testing/rhel-vm.md.

The script runs in a copy of the folder layout with fake id, sudo, getent, chown, ansible-playbook
and a fake end-to-end script, so no root and no network are necessary.
Run: python3 -m unittest discover -s e2e/rhel/tests. See docs/testing/test-catalog.md (T-206).
"""
import os
import re
import shutil
import stat
import subprocess
import tempfile
import unittest

REPO = os.path.join(os.path.dirname(__file__), "..", "..", "..")
SCRIPT = os.path.join(REPO, "e2e", "rhel-vm-test.sh")
GUIDE = os.path.join(REPO, "docs", "testing", "rhel-vm.md")


def write(path, content):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(content)
    os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)


class VmTestScriptTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp)
        self.repo = os.path.join(self.tmp, "omb")
        self.bin = os.path.join(self.tmp, "bin")
        self.home = os.path.join(self.tmp, "home", "admin")
        self.calls = os.path.join(self.tmp, "calls.log")
        os.makedirs(os.path.join(self.repo, "e2e"))
        shutil.copy(SCRIPT, os.path.join(self.repo, "e2e", "rhel-vm-test.sh"))
        write(os.path.join(self.repo, "e2e", "rhel-quadlet-e2e.sh"),
              '#!/bin/bash\necho "e2e TARGET=$TARGET CIS_SCAN=$CIS_SCAN PYTHONUSERBASE=${PYTHONUSERBASE:-} PATH=$PATH"\n'
              'mkdir -p cis-results\nexit ${FAKE_E2E_EXIT:-0}\n')
        log = f'echo "$(basename "$0") $*" >> {self.calls}\n'
        write(os.path.join(self.bin, "id"), '#!/bin/bash\necho "${FAKE_UID:-0}"\n')
        write(os.path.join(self.bin, "sudo"), "#!/bin/bash\n" + log)
        write(os.path.join(self.bin, "chown"), "#!/bin/bash\n" + log)
        write(os.path.join(self.bin, "getent"), f'#!/bin/bash\necho "admin:x:1000:1000::{self.home}:/bin/bash"\n')

    def user_ansible(self):
        write(os.path.join(self.home, ".local", "bin", "ansible-playbook"), "#!/bin/bash\n")

    def run_script(self, **env):
        environment = {"PATH": self.bin + ":/usr/bin:/bin"}
        environment.update(env)
        return subprocess.run(["bash", os.path.join(self.repo, "e2e", "rhel-vm-test.sh")],
                              cwd=self.tmp, env=environment, capture_output=True, text=True)

    def calls_made(self):
        if not os.path.exists(self.calls):
            return []
        with open(self.calls) as f:
            return f.read().splitlines()

    def test_starts_itself_again_with_sudo_when_not_root(self):
        run = self.run_script(FAKE_UID="1000")
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual([f"sudo {os.path.join(self.repo, 'e2e', 'rhel-vm-test.sh')}"],
                         [re.sub(r"/+", "/", c) for c in self.calls_made()])

    def test_uses_the_ansible_that_the_user_of_sudo_installed_with_pip(self):
        self.user_ansible()
        run = self.run_script(SUDO_USER="admin")
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        local = os.path.join(self.home, ".local")
        self.assertIn(f"e2e TARGET=local CIS_SCAN=1 PYTHONUSERBASE={local} PATH={local}/bin:", run.stdout)

    def test_uses_an_ansible_on_the_path_of_root(self):
        write(os.path.join(self.tmp, "rootbin", "ansible-playbook"), "#!/bin/bash\n")
        run = self.run_script(PATH=f"{self.bin}:{self.tmp}/rootbin:/usr/bin:/bin")
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        self.assertIn("e2e TARGET=local CIS_SCAN=1 PYTHONUSERBASE= PATH=", run.stdout)

    def test_stops_with_the_install_command_when_ansible_is_missing(self):
        run = self.run_script(SUDO_USER="admin")
        self.assertEqual(1, run.returncode)
        self.assertIn("python3.12 -m pip install ansible", run.stdout + run.stderr)
        self.assertNotIn("e2e TARGET", run.stdout)

    def test_writes_the_log_and_gives_the_files_to_the_user_of_sudo(self):
        self.user_ansible()
        self.run_script(SUDO_USER="admin")
        with open(os.path.join(self.repo, "e2e-cis.log")) as f:
            self.assertIn("e2e TARGET=local", f.read())
        self.assertIn("chown -R admin e2e-cis.log cis-results", self.calls_made())

    def test_returns_the_result_of_the_end_to_end_test(self):
        self.user_ansible()
        self.assertEqual(3, self.run_script(SUDO_USER="admin", FAKE_E2E_EXIT="3").returncode)

    def test_the_guide_installs_ansible_as_the_user_and_uses_the_script(self):
        with open(GUIDE) as f:
            guide = f.read()
        self.assertRegex(guide, r"(?m)^\s+python3\.12 -m pip install ansible$")
        self.assertNotIn("sudo python3.12", guide)
        self.assertIn("sudo e2e/rhel-vm-test.sh", guide)
        self.assertNotIn("TARGET=local CIS_SCAN=1 e2e/rhel-quadlet-e2e.sh", guide)

    def test_the_guide_checks_each_mount_on_its_own(self):
        # findmnt with more than one path prints nothing.
        with open(GUIDE) as f:
            for line in f:
                if "findmnt" in line:
                    self.assertIn('"$d"', line)


if __name__ == "__main__":
    unittest.main()
