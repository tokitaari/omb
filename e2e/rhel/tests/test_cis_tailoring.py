"""Tests for e2e/rhel/cis-tailoring.xml, the CIS Level 2 Server profile with the waivers for Podman.

Run: python3 -m unittest discover -s e2e/rhel/tests. See docs/testing/test-catalog.md (T-205).
"""
import os
import unittest
import xml.etree.ElementTree as ET

TAILORING = os.path.join(os.path.dirname(__file__), "..", "cis-tailoring.xml")
NS = "{http://checklists.nist.gov/xccdf/1.2}"
PREFIX = "xccdf_org.ssgproject.content_rule_"


def root():
    parser = ET.XMLParser(target=ET.TreeBuilder(insert_comments=True))
    return ET.parse(TAILORING, parser).getroot()


class CisTailoringTest(unittest.TestCase):

    def profile(self):
        profiles = root().findall(NS + "Profile")
        self.assertEqual(1, len(profiles))
        return profiles[0]

    def test_extends_the_cis_level2_server_profile_of_rocky_linux_9(self):
        tailoring = root()
        self.assertTrue(tailoring.find(NS + "benchmark").get("href").endswith("ssg-rl9-ds.xml"))
        profile = self.profile()
        self.assertEqual("xccdf_org.ssgproject.content_profile_cis", profile.get("extends"))
        self.assertEqual("xccdf_omb_profile_cis_podman", profile.get("id"))

    def test_only_turns_rules_off_and_each_has_a_reason(self):
        children = list(self.profile())
        selects = [c for c in children if c.tag == NS + "select"]
        self.assertTrue(selects, "no waived rules")
        for select in selects:
            self.assertTrue(select.get("idref").startswith(PREFIX), select.get("idref"))
            self.assertEqual("false", select.get("selected"), select.get("idref"))
            before = children[children.index(select) - 1]
            self.assertIs(ET.Comment, before.tag, f"no reason comment before {select.get('idref')}")
            self.assertGreater(len(before.text.strip()), 20, select.get("idref"))

    def test_waives_the_group_rule_for_the_container_image_layers(self):
        # Files in /var/lib/containers/storage/overlay keep the groups of the image (for example
        # 42 shadow). The host does not have these groups (first CIS Level 2 VM run, T-205).
        waived = {s.get("idref") for s in self.profile().iter(NS + "select")}
        self.assertIn(PREFIX + "file_permissions_ungroupowned", waived)
        self.assertNotIn(PREFIX + "audit_rules_privileged_commands", waived, "the role adds the audit rule")

    def test_waives_ipv4_forwarding_for_the_podman_bridge_network(self):
        waived = {s.get("idref") for s in self.profile().iter(NS + "select")}
        self.assertIn(PREFIX + "sysctl_net_ipv4_ip_forward", waived)

    def test_waives_the_passwords_that_the_kickstart_does_not_set(self):
        # The kickstart contains no passwords (T-204). Each customer sets the root and boot loader
        # passwords in its own installation process (decision of the product owner after the 0.3.4 VM run).
        waived = {s.get("idref") for s in self.profile().iter(NS + "select")}
        self.assertIn(PREFIX + "ensure_root_password_configured", waived)
        self.assertIn(PREFIX + "grub2_password", waived)


if __name__ == "__main__":
    unittest.main()
