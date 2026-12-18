"""Tests for the CIS scan of e2e/rhel-quadlet-e2e.sh (function cis_scan) with a fake oscap.

Run: python3 -m unittest discover -s e2e/rhel/tests. See docs/testing/test-catalog.md (T-205).
"""
import os
import re
import shutil
import stat
import subprocess
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(__file__), "..", "..", "rhel-quadlet-e2e.sh")


def cis_scan_function():
    with open(SCRIPT) as f:
        return re.search(r"(?ms)^cis_scan\(\) \{\n.*?^\}\n", f.read()).group(0)


class CisScanTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp)
        os.makedirs(os.path.join(self.tmp, "bin"))
        self.oscap = os.path.join(self.tmp, "bin", "oscap")

    def scan(self, exit_code):
        with open(self.oscap, "w") as f:
            f.write(f'#!/bin/bash\necho "$PATH" > "{self.tmp}/path"\necho "$*" > "{self.tmp}/args"\nexit {exit_code}\n')
        os.chmod(self.oscap, os.stat(self.oscap).st_mode | stat.S_IXUSR)
        program = ('fail() { echo "FAIL: $*"; exit 9; }\ncis_datastream() { echo ds.xml; }\nCIS_PROFILE=p\n'
                   + cis_scan_function() + "cis_scan before\necho done\n")
        environment = {"PATH": os.path.join(self.tmp, "bin") + ":/home/admin/.local/bin:/home/admin/bin:/usr/bin:/bin"}
        return subprocess.run(["bash", "-c", program], cwd=self.tmp, env=environment, capture_output=True, text=True)

    def read(self, name):
        with open(os.path.join(self.tmp, name)) as f:
            return f.read().strip()

    def test_scans_with_the_path_of_root_not_the_path_of_the_user(self):
        # The rules root_path_all_dirs and no_dirs_unowned_by_root check the PATH of the scan. In the
        # first CIS Level 2 VM run, the Ansible of the user put ~/.local/bin and missing folders in it.
        result = self.scan(0)
        self.assertIn("done", result.stdout, result.stdout + result.stderr)
        self.assertEqual("/usr/sbin:/usr/bin", self.read("path"))
        self.assertIn("--tailoring-file e2e/rhel/cis-tailoring.xml --profile p --results cis-results/before.xml", self.read("args"))

    def test_failed_rules_are_a_result_not_an_error(self):
        self.assertIn("done", self.scan(2).stdout)

    def test_an_oscap_error_stops_the_test(self):
        self.assertIn("FAIL: oscap scan 'before' failed", self.scan(1).stdout)


if __name__ == "__main__":
    unittest.main()
