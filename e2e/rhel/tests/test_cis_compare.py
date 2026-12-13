"""Tests for e2e/rhel/cis-compare.py, which finds CIS rules that the omb_rhel role breaks.

Run: python3 -m unittest discover -s e2e/rhel/tests. See docs/testing/test-catalog.md (T-205).
"""
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(__file__)
SCRIPT = os.path.join(HERE, "..", "cis-compare.py")
PREFIX = "xccdf_org.ssgproject.content_rule_"


def results(**rules):
    lines = "".join(
        f'<rule-result idref="{PREFIX}{rule}" severity="medium"><result>{result}</result></rule-result>'
        for rule, result in rules.items())
    return ('<?xml version="1.0"?><Benchmark xmlns="http://checklists.nist.gov/xccdf/1.2">'
            f'<TestResult id="x">{lines}</TestResult></Benchmark>')


class CisCompareTest(unittest.TestCase):

    def run_compare(self, before, after):
        with tempfile.TemporaryDirectory() as tmp:
            paths = []
            for name, content in (("before.xml", before), ("after.xml", after)):
                path = os.path.join(tmp, name)
                with open(path, "w") as f:
                    f.write(content)
                paths.append(path)
            return subprocess.run([sys.executable, SCRIPT, *paths], capture_output=True, text=True)

    def test_passes_when_no_rule_gets_worse(self):
        run = self.run_compare(results(a="pass", b="fail"), results(a="pass", b="fail"))
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        self.assertIn("0 rules broken", run.stdout)

    def test_fails_and_names_the_rule_that_passed_before_and_fails_after(self):
        run = self.run_compare(results(a="pass", b="pass"), results(a="pass", b="fail"))
        self.assertEqual(1, run.returncode)
        self.assertIn(PREFIX + "b", run.stdout)
        self.assertNotIn(PREFIX + "a", run.stdout)

    def test_an_error_after_counts_as_broken(self):
        run = self.run_compare(results(a="pass"), results(a="error"))
        self.assertEqual(1, run.returncode)

    def test_a_rule_that_failed_before_is_not_the_role(self):
        run = self.run_compare(results(a="fail", b="notapplicable"), results(a="fail", b="fail"))
        self.assertEqual(0, run.returncode, run.stdout)

    def test_unreadable_results_fail(self):
        run = self.run_compare("not xml", results(a="pass"))
        self.assertNotEqual(0, run.returncode)


if __name__ == "__main__":
    unittest.main()
