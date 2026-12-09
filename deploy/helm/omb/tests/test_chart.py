"""Render tests for the OMB Helm chart. Run: python3 -m unittest discover -s deploy/helm/omb/tests

Requires the helm binary. See docs/testing/test-catalog.md (T-25).
"""
import os
import subprocess
import unittest

import yaml

CHART = os.path.join(os.path.dirname(__file__), "..")


def render(*sets, expect_failure=False):
    args = ["helm", "template", "omb", CHART]
    for s in sets:
        args += ["--set", s]
    result = subprocess.run(args, capture_output=True, text=True)
    if expect_failure:
        return result
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(result.stdout) if d}


def deployment(docs):
    return docs[("Deployment", "omb")]


def container(docs):
    return deployment(docs)["spec"]["template"]["spec"]["containers"][0]


class ChartTest(unittest.TestCase):

    def test_lint_passes(self):
        result = subprocess.run(["helm", "lint", CHART, "--strict"], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_single_instance_with_recreate_strategy_keeps_order(self):
        spec = deployment(render())["spec"]
        self.assertEqual(1, spec["replicas"])
        self.assertEqual("Recreate", spec["strategy"]["type"])

    def test_more_than_one_replica_is_refused(self):
        result = render("replicaCount=2", expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("replicaCount must be 1", result.stderr)

    def test_probes_use_actuator_health_groups_on_management_port(self):
        c = container(render())
        self.assertEqual("/actuator/health/liveness", c["livenessProbe"]["httpGet"]["path"])
        self.assertEqual("/actuator/health/readiness", c["readinessProbe"]["httpGet"]["path"])
        self.assertEqual("management", c["livenessProbe"]["httpGet"]["port"])
        self.assertIn("startupProbe", c)

    def test_routes_are_mounted_from_configmap(self):
        docs = render()
        config = docs[("ConfigMap", "omb")]["data"]["application.yml"]
        self.assertIn("routes:", config)
        c = container(docs)
        env = {e["name"]: e for e in c["env"]}
        self.assertEqual("optional:file:/config/application.yml", env["SPRING_CONFIG_ADDITIONAL_LOCATION"]["value"])
        self.assertIn({"name": "config", "mountPath": "/config", "readOnly": True}, c["volumeMounts"])

    def test_passwords_come_from_existing_secret_not_configmap(self):
        docs = render("secrets.existingSecret=omb-credentials")
        env = {e["name"]: e for e in container(docs)["env"]}
        for name in ["RABBITMQ_PASSWORD", "IBMMQ_PASSWORD", "OMB_DB_PASSWORD"]:
            self.assertEqual({"name": "omb-credentials", "key": name}, env[name]["valueFrom"]["secretKeyRef"])
        self.assertNotIn("password", docs[("ConfigMap", "omb")]["data"]["application.yml"].lower())

    def test_runs_as_non_root_with_read_only_root_filesystem(self):
        docs = render()
        pod = deployment(docs)["spec"]["template"]["spec"]
        c = container(docs)
        self.assertTrue(pod["securityContext"]["runAsNonRoot"])
        self.assertTrue(c["securityContext"]["readOnlyRootFilesystem"])
        self.assertFalse(c["securityContext"]["allowPrivilegeEscalation"])
        self.assertIn({"name": "tmp", "mountPath": "/tmp"}, c["volumeMounts"])

    def test_metrics_are_scrapeable(self):
        docs = render()
        service = docs[("Service", "omb")]
        self.assertEqual("/actuator/prometheus", service["metadata"]["annotations"]["prometheus.io/path"])
        self.assertNotIn(("ServiceMonitor", "omb"), docs)
        self.assertIn(("ServiceMonitor", "omb"), render("metrics.serviceMonitor.enabled=true"))

    def test_dead_letter_alert_is_optional_and_fires_on_any_new_dead_letter(self):
        self.assertNotIn(("PrometheusRule", "omb"), render())
        rule_doc = render("metrics.prometheusRule.enabled=true")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        alert = rules["OmbDeadLetters"]
        self.assertIn("increase(omb_dead_letters_total", alert["expr"])
        self.assertIn("> 0", alert["expr"])
        self.assertEqual("warning", alert["labels"]["severity"])
        self.assertIn("{{ $labels.route }}", alert["annotations"]["summary"])


if __name__ == "__main__":
    unittest.main()
