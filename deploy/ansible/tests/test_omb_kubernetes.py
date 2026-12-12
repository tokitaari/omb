"""Render tests for the Ansible role tokitaari.omb.omb_kubernetes (Helm release on Kubernetes).

Run: python3 -m unittest discover -s deploy/ansible/tests (needs jinja2 and pyyaml).
See docs/testing/test-catalog.md (T-189).
"""
import os
import re
import unittest

import jinja2
import yaml

ROOT = os.path.join(os.path.dirname(__file__), "..")
ROLE = os.path.join(ROOT, "roles", "omb_kubernetes")
REPO = os.path.join(ROOT, "..", "..")
CHART_VALUES = os.path.join(REPO, "deploy", "helm", "omb", "values.yaml")


def pom_version():
    with open(os.path.join(REPO, "pom.xml")) as f:
        return re.search(r"<artifactId>omb</artifactId>\s*<version>([^<]+)</version>", f.read()).group(1)


def defaults():
    with open(os.path.join(ROLE, "defaults", "main.yml")) as f:
        return yaml.safe_load(f)


def values(**overrides):
    """The Helm values the role derives (templates/helm-values.yml.j2), as a dict."""
    env = jinja2.Environment(loader=jinja2.FileSystemLoader(os.path.join(ROLE, "templates")),
                             undefined=jinja2.StrictUndefined)
    env.filters["to_json"] = lambda v: __import__("json").dumps(v)
    variables = defaults()
    variables["omb_kubernetes_credentials_checksum"] = "abc123"
    variables.update(overrides)
    return yaml.safe_load(env.get_template("helm-values.yml.j2").render(**variables))


class HelmValuesTest(unittest.TestCase):

    def test_versions_follow_the_project(self):
        self.assertEqual(pom_version(), defaults()["omb_version"])
        self.assertEqual("oci://ghcr.io/tokitaari/charts/omb", defaults()["omb_chart"])
        self.assertEqual(pom_version(), values()["image"]["tag"])

    def test_configuration_goes_into_the_chart(self):
        config = "omb:\n  routes:\n    - id: a\n"
        self.assertEqual(config, values(omb_config=config)["config"])

    def test_passwords_stay_in_the_secret(self):
        v = values(omb_secrets={"RABBITMQ_PASSWORD": "r", "IBMMQ_PASSWORD": "i", "OMB_SMB_NAS_PASSWORD": "s",
                                "OMB_DB_MIGRATION_PASSWORD": "m", "OIDC_CLIENT_SECRET": "o"},
                   omb_database_password="d")
        self.assertEqual("omb-credentials", v["secrets"]["existingSecret"])
        # Keys the chart reads by itself are not repeated; the others become environment variables.
        self.assertEqual(["OMB_SMB_NAS_PASSWORD"], v["secrets"]["extraEnv"])
        rendered = yaml.safe_dump(v)
        for password in ("r", "i", "s", "m", "o", "d"):
            self.assertNotIn(": " + password + "\n", rendered)

    def test_a_changed_credential_restarts_the_pod(self):
        annotations = values()["podAnnotations"]
        self.assertEqual("abc123", annotations["omb.tokitaari.io/credentials-checksum"])

    def test_external_database(self):
        v = values(omb_database_url="jdbc:postgresql://db.example.com:5432/omb", omb_database_user="bridge")
        self.assertEqual({"url": "jdbc:postgresql://db.example.com:5432/omb", "username": "bridge"}, v["database"])
        self.assertFalse(v["postgresql"]["enabled"])

    def test_built_in_cloudnativepg_database(self):
        v = values(omb_database="cloudnativepg")
        self.assertTrue(v["postgresql"]["enabled"])
        self.assertNotIn("database", v)

    def test_derived_keys_exist_in_the_chart(self):
        with open(CHART_VALUES) as f:
            chart = yaml.safe_load(f)
        for key, value in values().items():
            self.assertIn(key, chart, key)
            if isinstance(value, dict):
                for sub in value:
                    if key != "podAnnotations":
                        self.assertIn(sub, chart[key], key + "." + sub)


class RoleTasksTest(unittest.TestCase):

    def setUp(self):
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            self.tasks = yaml.safe_load(f)

    def task(self, module):
        return [t for t in self.tasks if module in t]

    def test_credentials_are_never_logged(self):
        for t in self.tasks:
            text = yaml.safe_dump(t)
            if "omb_kubernetes_credentials" in text and "set_fact" not in text and "hash" not in text:
                self.assertTrue(t.get("no_log"), t["name"])
        secret = [t for t in self.task("kubernetes.core.k8s") if "Secret" in yaml.safe_dump(t)]
        self.assertTrue(secret and all(t.get("no_log") for t in secret))

    def test_helm_release_waits_and_rolls_back(self):
        (helm,) = [t for t in self.task("kubernetes.core.helm") if t["kubernetes.core.helm"].get("state") != "absent"]
        args = helm["kubernetes.core.helm"]
        self.assertEqual("{{ omb_chart }}", args["chart_ref"])
        self.assertEqual("{{ omb_version }}", args["chart_version"])
        self.assertTrue(args["wait"])
        self.assertTrue(args["atomic"])


if __name__ == "__main__":
    unittest.main()
