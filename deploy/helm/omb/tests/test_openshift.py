"""Render tests: the chart runs under OpenShift's restricted-v2 security context constraint.

Run: python3 -m unittest discover -s deploy/helm/omb/tests (needs helm). See docs/testing/test-catalog.md (T-177).
"""
import os
import subprocess
import unittest

import yaml

CHART = os.path.join(os.path.dirname(__file__), "..")
OPENSHIFT = "security.openshift.io/v1/SecurityContextConstraints"


def render(*sets, api_versions=()):
    args = ["helm", "template", "omb", CHART]
    for api in api_versions:
        args += ["--api-versions", api]
    for s in sets:
        args += ["--set", s]
    result = subprocess.run(args, capture_output=True, text=True)
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(result.stdout) if d}


def pod_security(docs):
    return docs[("Deployment", "omb")]["spec"]["template"]["spec"]["securityContext"]


class OpenShiftTest(unittest.TestCase):

    def test_kubernetes_runs_as_the_image_user_with_fixed_ids(self):
        self.assertEqual({"runAsNonRoot": True, "runAsUser": 65532, "runAsGroup": 65532, "fsGroup": 65532,
                          "seccompProfile": {"type": "RuntimeDefault"}}, pod_security(render()))

    def test_openshift_is_detected_and_assigns_the_ids_itself(self):
        # restricted-v2 refuses fixed user, group and fsGroup ids outside the namespace's range.
        self.assertEqual({"runAsNonRoot": True, "seccompProfile": {"type": "RuntimeDefault"}},
                         pod_security(render(api_versions=(OPENSHIFT,))))

    def test_openshift_can_be_set_explicitly(self):
        self.assertNotIn("runAsUser", pod_security(render("openshift=true")))
        self.assertEqual(65532, pod_security(render("openshift=false", api_versions=(OPENSHIFT,)))["runAsUser"])

    def test_container_stays_locked_down_on_openshift(self):
        docs = render(api_versions=(OPENSHIFT,))
        container = docs[("Deployment", "omb")]["spec"]["template"]["spec"]["containers"][0]
        self.assertEqual({"allowPrivilegeEscalation": False, "readOnlyRootFilesystem": True,
                          "capabilities": {"drop": ["ALL"]}}, container["securityContext"])

    def test_own_pod_security_settings_are_kept_on_kubernetes(self):
        security = pod_security(render("podSecurityContext.runAsUser=1234"))
        self.assertEqual(1234, security["runAsUser"])


if __name__ == "__main__":
    unittest.main()
