"""The Argo CD examples in deploy/gitops/argocd install the released chart from ghcr.io.

Run: python3 -m unittest discover -s deploy/helm/omb/tests (needs helm). See docs/testing/test-catalog.md
(T-199, T-201).
"""
import os
import subprocess
import tempfile
import unittest

import yaml

CHART = os.path.join(os.path.dirname(__file__), "..")
REPO = os.path.join(CHART, "..", "..", "..")
ARGOCD = os.path.join(REPO, "deploy", "gitops", "argocd")


def load(path):
    with open(path) as f:
        return yaml.safe_load(f)


class ArgoCdExampleTest(unittest.TestCase):

    def setUp(self):
        self.application = load(os.path.join(ARGOCD, "application.yaml"))
        self.repository = load(os.path.join(ARGOCD, "repository.yaml"))
        self.source = self.application["spec"]["source"]

    def test_application_follows_the_released_chart(self):
        self.assertEqual("argoproj.io/v1alpha1", self.application["apiVersion"])
        self.assertEqual("Application", self.application["kind"])
        self.assertEqual("omb", self.source["chart"])
        # The chart version of this commit: raised with every release, like the chart itself.
        self.assertEqual(load(os.path.join(CHART, "Chart.yaml"))["version"], str(self.source["targetRevision"]))
        # The release workflow pushes to oci://ghcr.io/tokitaari/charts.
        with open(os.path.join(REPO, ".github", "workflows", "release.yml")) as f:
            self.assertIn("oci://ghcr.io/tokitaari/charts", f.read())
        self.assertEqual("ghcr.io/tokitaari/charts", self.source["repoURL"])

    def test_repository_secret_enables_oci(self):
        self.assertEqual("repository", self.repository["metadata"]["labels"]["argocd.argoproj.io/secret-type"])
        data = self.repository["stringData"]
        self.assertEqual({"type": "helm", "url": self.source["repoURL"], "enableOCI": "true"},
                         {k: data[k] for k in ("type", "url", "enableOCI")})

    def test_values_render_with_the_chart_and_hold_no_passwords(self):
        values = self.source["helm"]["valuesObject"]
        self.assertEqual("omb-credentials", values["secrets"]["existingSecret"])
        for key in ("rabbitmqPassword", "ibmmqPassword", "databasePassword", "oidcClientSecret"):
            self.assertNotIn(key, values["secrets"])
        with tempfile.NamedTemporaryFile("w", suffix=".yaml") as f:
            yaml.safe_dump(values, f)
            f.flush()
            result = subprocess.run(["helm", "template", "omb", CHART, "-f", f.name], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        kinds = sorted(d["kind"] for d in yaml.safe_load_all(result.stdout) if d)
        # existingSecret: the chart creates no Secret of its own.
        self.assertEqual(["ConfigMap", "Deployment", "NetworkPolicy", "Service"], kinds)


if __name__ == "__main__":
    unittest.main()


class ArgoCdRootApplicationTest(unittest.TestCase):
    """T-201: root-application.yaml lets Argo CD apply the other examples from a Git repository."""

    def setUp(self):
        self.root = load(os.path.join(ARGOCD, "root-application.yaml"))

    def test_root_application_watches_a_git_path(self):
        self.assertEqual("argoproj.io/v1alpha1", self.root["apiVersion"])
        self.assertEqual("Application", self.root["kind"])
        self.assertEqual("argocd", self.root["metadata"]["namespace"])
        source = self.root["spec"]["source"]
        self.assertNotIn("chart", source)
        self.assertTrue(source["repoURL"].endswith(".git"), source["repoURL"])
        self.assertTrue(source["path"])
        self.assertTrue(source["targetRevision"])

    def test_root_application_applies_into_the_argocd_namespace_and_syncs_itself(self):
        self.assertEqual("argocd", self.root["spec"]["destination"]["namespace"])
        self.assertEqual({"prune": True, "selfHeal": True}, self.root["spec"]["syncPolicy"]["automated"])

    def test_the_examples_it_applies_live_in_the_argocd_namespace(self):
        # Application and repository Secret must name their namespace: the root applies them as files.
        for name in ("application.yaml", "repository.yaml"):
            self.assertEqual("argocd", load(os.path.join(ARGOCD, name))["metadata"]["namespace"], name)
