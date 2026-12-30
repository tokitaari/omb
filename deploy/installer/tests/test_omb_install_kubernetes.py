"""Unit tests of omb-install --kubernetes (T-307 to T-310, T-324 and T-328 in docs/testing/test-catalog.md).

The tests use a fake cluster. They need Python 3.9 or later, but no helm and no kubectl.
Run with: python3 -m unittest discover -s deploy/installer/tests
"""
import base64
import contextlib
import io
import json
import os
import re
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path[:0] = [os.path.join(HERE, ".."), HERE]

import omb_install  # noqa: E402
import omb_install_kubernetes as k8s  # noqa: E402
from omb_install import Answers, InstallError  # noqa: E402
from test_omb_install import DIGEST, FakeTerminal, Result  # noqa: E402

EXTERNAL = {"database": {"url": "jdbc:postgresql://db/omb"}, "rabbitmq": {"enabled": "yes", "host": "rabbit"}}
PASSWORDS = {"DB_PASSWORD": "db-secret", "RABBITMQ_PASSWORD": "rabbit-secret", "ADMIN_PASSWORD": "admin-secret"}
OPERATOR = "clusters.postgresql.cnpg.io"


class FakeCluster:
    """Stands in for helm and kubectl. The objects are Python values."""

    def __init__(self):
        self.objects, self.revisions, self.calls, self.inputs = {}, [], [], []
        self.namespaces, self.resources, self.forbidden = {"default"}, "", set()
        self.helm_version, self.reachable, self.broken, self.interrupt = "v3.22.0", True, set(), False
        self.dump_code = 0

    def run(self, cmd, input=None, env=None):
        self.calls.append(cmd)
        if input:
            self.inputs.append(input)
        if cmd[1:] == ["config", "current-context"]:
            return Result(stdout="prod\n")
        if cmd[:2] == ["helm", "version"]:
            return Result(stdout=self.helm_version)
        assert cmd[2] == "prod", cmd
        return (self.helm if cmd[0] == "helm" else self.kubectl)(cmd[4], cmd[5:], cmd[1:5], input)

    def kubectl(self, namespace, args, _, input):
        verb = args[0]
        if verb == "version":
            return Result(stdout='{"serverVersion": {"gitVersion": "v1.36.1"}}') if self.reachable else Result(1, stderr="refused")
        if verb == "auth":
            return Result(stdout="no\n" if args[3] in self.forbidden else "yes\n")
        if verb == "api-resources":
            return Result(stdout=self.resources)
        if verb == "create":
            self.namespaces.add(args[2])
        if verb == "get" and args[1] == "namespace":
            return Result(stdout="namespace/" + args[2] if args[2] in self.namespaces else "")
        if verb == "get" and args[1] == "pods" and "jsonpath" in args[-1]:
            return Result(stdout="omb-db-1")
        if verb == "get" and args[2] == "--selector" and args[1] == "configmap":
            labels = dict(part.split("=") for part in args[3].split(","))
            found = [item for (kind, _), item in self.objects.items() if kind == "configmap"
                     and labels.items() <= item["metadata"].get("labels", {}).items()]
            return Result(stdout=json.dumps({"kind": "List", "items": found}))
        if verb == "get" and args[1] not in ("pods", "events"):
            found = self.objects.get((args[1], args[2]))
            return Result(stdout=json.dumps(found) if found else "")
        if verb == "logs":
            return Result(stdout="Caused by: the cause\n\tat a.b(C.java:1)\n")
        if verb == "apply":
            assert namespace in self.namespaces
            item = json.loads(input)
            self.objects[(item["kind"].lower(), item["metadata"]["name"])] = item
        if verb == "delete":
            self.objects.pop((args[1], args[2]), None)
        return Result()

    def helm(self, namespace, args, _, input):
        verb = args[0]
        if verb == "history":
            return Result(stdout=json.dumps(self.revisions)) if self.revisions else Result(1, stderr="Error: release: not found")
        if verb == "uninstall":
            self.revisions = []
            self.objects.pop(("deployment", "omb"), None)
            return Result()
        if verb == "upgrade" and self.revisions and self.revisions[-1]["status"].startswith("pending"):
            return Result(1, stderr="another operation is in progress")
        image = json.loads(input)["image"]["tag"] if input else self.revisions[int(args[2]) - 1]["image"]
        good = image.split("@")[0] not in self.broken
        self.revisions.append({"revision": len(self.revisions) + 1, "status": "deployed" if good else "failed", "image": image})
        if self.interrupt and verb == "upgrade":
            self.revisions[-1]["status"] = "pending-upgrade"
            raise KeyboardInterrupt
        if good:
            for old in self.revisions[:-1]:
                old["status"] = "superseded" if old["status"] == "deployed" else old["status"]
            self.objects[("deployment", "omb")] = {"status": {"readyReplicas": 1}}
            if input and json.loads(input)["postgresql"]["enabled"]:
                self.objects[(OPERATOR, "omb-db")] = {"spec": {"instances": 1}, "status": {"readyInstances": 1}}
        return Result(0 if good else 1, stderr="" if good else "level=WARN msg=x\nError: UPGRADE FAILED: not ready\ncontext deadline exceeded")

    def pipe(self, cmd, source=None, target=None):
        self.calls.append(cmd)
        if target:
            open(target, "w").close()
        return Result(self.dump_code, stderr="no space left")

    def secret(self, name="omb-credentials"):
        data = self.objects[("secret", name)]["data"]
        return {k: base64.b64decode(v).decode() for k, v in data.items()}

    def commands(self, text):
        return [" ".join(c) for c in self.calls if text in " ".join(c)]


class ClusterTest(unittest.TestCase):

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = folder.name
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.folder)
        self.release()
        self.cluster = FakeCluster()

    def release(self, version="0.4.0", **more):
        images = {"bridge": {"name": "ghcr.io/tokitaari/omb", "tag": version, "digest": DIGEST},
                  "postgres": {"name": "docker.io/library/postgres", "tag": "18.7", "digest": DIGEST}}
        with open(os.path.join(self.folder, "release.json"), "w") as f:
            json.dump(dict(more, version=version, images=images), f)

    def installer(self, terminal=None, **options):
        self.terminal = terminal or FakeTerminal(interactive=False)
        return k8s.KubernetesInstaller(omb_install.Release(self.folder), system=self.cluster, terminal=self.terminal, **options)

    def install(self, values=EXTERNAL, given=None, variables=None):
        self.installer().install(Answers(values, variables), PASSWORDS if given is None else given, yes=True)
        return self.values()

    def values(self):
        return json.loads([i for i in self.cluster.inputs if "configSource" in i][-1])

    def state(self):
        return json.loads(self.cluster.objects[("configmap", "omb-installer")]["data"]["state.json"])


class KubernetesInstallTest(ClusterTest):
    """T-307: check, install and status."""

    def test_check_changes_nothing(self):
        self.installer().check()
        self.assertIn("context prod, namespace omb, release omb", self.terminal.output())
        self.assertEqual(({}, []), (self.cluster.objects, self.cluster.inputs))

    def test_problems_stop_before_the_first_change(self):
        for name, change, message in (
                ("cluster", lambda: setattr(self.cluster, "reachable", False), "no connection to the cluster"),
                ("helm", lambda: setattr(self.cluster, "helm_version", "v3.7.2"), "3.8 or later"),
                ("permission", lambda: self.cluster.forbidden.add("secrets"), "permission to create: secrets"),
                ("namespace", lambda: self.cluster.forbidden.add("namespaces"), "permission to create: namespaces")):
            with self.subTest(name):
                self.setUp()
                change()
                for command in (lambda: self.installer().check(), self.install):
                    with self.assertRaisesRegex(InstallError, "Nothing changed"):
                        command()
                    self.assertIn(message, self.terminal.output())
                self.assertEqual({}, self.cluster.objects)

    def test_a_program_that_is_missing(self):
        def missing(cmd, input=None):
            raise FileNotFoundError(cmd[0])
        self.cluster.run = missing
        with self.assertRaisesRegex(InstallError, "kubectl is not installed"):
            self.installer().check()

    def test_the_chart_gets_the_answers(self):
        values = self.install({"database": {"url": "jdbc:postgresql://db/omb", "user": "bridge"},
                               "rabbitmq": {"enabled": "yes", "host": "rabbit", "virtual-host": "prod"},
                               "web": {"admin-user": "ops"}, "images": {"bridge": "registry/omb"}},
                              dict(PASSWORDS, OMB_SMB_NAS_PASSWORD="nas-secret"), {"OMB_SMB_NAS_PASSWORD": ""})
        self.assertEqual({"repository": "registry/omb", "tag": "0.4.0@" + DIGEST}, values["image"])
        self.assertEqual({"enabled": True, "host": "rabbit", "port": 5672, "username": "omb"}, values["rabbitmq"])
        self.assertEqual({"enabled": False}, values["ibmmq"])
        self.assertEqual({"url": "jdbc:postgresql://db/omb", "username": "bridge"}, values["database"])
        self.assertEqual("database", values["configSource"])
        self.assertIn('username: "ops"', values["config"])
        self.assertIn('virtual-host: "prod"', values["config"])
        self.assertEqual(["OMB_ADMIN_PASSWORD_HASH", "OMB_SMB_NAS_PASSWORD"], values["secrets"]["extraEnv"])
        secret = self.cluster.secret()
        self.assertEqual(("db-secret", "rabbit-secret", "nas-secret"),
                         tuple(secret[k] for k in ("OMB_DB_PASSWORD", "RABBITMQ_PASSWORD", "OMB_SMB_NAS_PASSWORD")))
        self.assertTrue(secret["OMB_ADMIN_PASSWORD_HASH"].startswith("{pbkdf2"))
        self.assertIn("omb", self.cluster.namespaces)

    def test_no_password_is_in_a_command_the_values_or_the_config_map(self):
        values = self.install()
        text = json.dumps([self.cluster.calls, values, self.cluster.objects[("configmap", "omb-installer")]]) + self.terminal.output()
        for secret in PASSWORDS.values():
            self.assertNotIn(secret, text)
            self.assertNotIn(base64.b64encode(secret.encode()).decode(), text)

    def test_more_users_of_the_web_ui(self):
        """T-338"""
        answers = Answers.parse("[database]\nurl = jdbc:postgresql://db/omb\n[user anna]\nrole = operator\n")
        given = {"DB_PASSWORD": "d", "ADMIN_PASSWORD": "a", "WEB_USER_ANNA_PASSWORD": "anna-secret"}
        self.installer().install(answers, given, yes=True)
        first, before = self.values(), self.cluster.secret()
        self.assertIn('username: "anna"\n        password: "${OMB_WEB_USER_ANNA_PASSWORD_HASH}"\n        roles: [operator]', first["config"])
        self.assertEqual(["OMB_ADMIN_PASSWORD_HASH", "OMB_WEB_USER_ANNA_PASSWORD_HASH"], first["secrets"]["extraEnv"])
        self.assertTrue(before["OMB_WEB_USER_ANNA_PASSWORD_HASH"].startswith("{pbkdf2"))
        self.assertNotIn("anna-secret", json.dumps([self.cluster.calls, self.cluster.inputs]) + self.terminal.output())
        self.installer().install(answers, {}, yes=True)
        self.assertEqual((first, before), (self.values(), self.cluster.secret()))
        answers.users.clear()
        self.installer().install(answers, {}, yes=True)
        self.assertIn("REMOVE these users", self.terminal.output())
        self.assertNotIn("OMB_WEB_USER_ANNA_PASSWORD_HASH", self.cluster.secret())

    def test_the_password_of_a_removed_connection_is_not_the_hash_of_a_user(self):
        variable = "OMB_WEB_USER_ANNA_PASSWORD_HASH"
        self.install(given=dict(PASSWORDS, **{variable: "plain"}), variables={variable: ""})
        answers = Answers.parse("[database]\nurl = jdbc:postgresql://db/omb\n[user anna]\nrole = operator\n")
        with self.assertRaisesRegex(InstallError, "missing passwords: WEB_USER_ANNA_PASSWORD"):
            self.installer().install(answers, {}, yes=True)

    def test_a_database_in_the_cluster(self):
        answers = {"database": {"type": "cloudnativepg"}, "kubernetes": {"database-instances": "3", "storage-class": "fast"}}
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.install(answers)
        self.assertIn("operator is not in the cluster", self.terminal.output())
        self.cluster.resources = OPERATOR + "\n"
        values = self.install(answers)
        self.assertEqual({"enabled": True, "instances": 3, "storage": {"size": "5Gi", "storageClass": "fast"}}, values["postgresql"])
        self.assertEqual(["OMB_ADMIN_PASSWORD_HASH"], list(self.cluster.secret()))
        with self.assertRaisesRegex(InstallError, "use external or cloudnativepg"):
            self.install({"database": {"type": "container"}})

    def test_a_second_run_keeps_the_passwords(self):
        first = self.install()
        before = self.cluster.secret()
        self.assertEqual(first, self.install(given={}))
        self.assertEqual(before, self.cluster.secret())
        self.assertEqual(first, self.install())
        changed = self.install(given={"RABBITMQ_PASSWORD": "new"})
        self.assertNotEqual(first["podAnnotations"], changed["podAnnotations"])

    def test_a_removed_variable_leaves_the_secret(self):
        self.install(given=dict(PASSWORDS, OMB_X="x"), variables={"OMB_X": ""})
        self.install(given={})
        self.assertNotIn("OMB_X", self.cluster.secret())

    def test_the_questions(self):
        self.cluster.resources = OPERATOR
        # Database, instances, size, no RabbitMQ, no IBM MQ, variables, administrator, branding, continue.
        terminal = FakeTerminal(["2", "", "10Gi", "n", "n", "", "", "", "", "y"], ["a", "a"])
        self.installer(terminal).install()
        self.assertEqual(([], []), (terminal.lines, terminal.passwords))
        self.assertEqual("10Gi", self.values()["postgresql"]["storage"]["size"])
        self.assertIn("port-forward service/omb 8080:8080", terminal.output())
        self.assertNotIn("firewalld", terminal.output())

    def test_a_release_of_a_different_tool_is_not_changed(self):
        self.cluster.revisions = [{"revision": 1, "status": "deployed", "image": "x"}]
        for command in (lambda: self.installer().check(), self.install, lambda: self.installer().uninstall(yes=True)):
            with self.assertRaisesRegex(InstallError, "this installer did not make it"):
                command()

    def test_the_status(self):
        self.assertFalse(self.installer().status())
        self.install()
        self.assertTrue(self.installer().status())
        self.cluster.objects[("deployment", "omb")] = {"status": {}}
        self.assertFalse(self.installer().status())

    def test_names_of_the_objects(self):
        installer = self.installer(name="bridge", namespace="mq")
        self.assertEqual(("bridge-omb", "bridge-omb-db"), (installer.deployment, installer.cluster))
        for name in ("-x", "a b", "A", "x" * 41):
            with self.subTest(name), self.assertRaises(InstallError):
                self.installer(name=name)


class KubernetesFailureTest(ClusterTest):
    """T-308: after a failure, the last revision that worked runs again with its passwords."""

    def test_the_first_installation(self):
        self.cluster.broken.add("0.4.0")
        with self.assertRaisesRegex(InstallError, "installation failed.*run the same command again"):
            self.install()
        self.assertIn("Caused by: the cause", self.terminal.output())
        self.assertNotIn("C.java", self.terminal.output())
        self.assertEqual(("installing", None), (self.state()["status"], self.state()["completed"]))
        self.cluster.broken.clear()
        self.install(given={})
        self.assertEqual("installed", self.state()["status"])

    def test_a_wrong_change_of_the_settings(self):
        self.install()
        before = (self.cluster.secret(), self.cluster.objects[("configmap", "omb-installer")]["data"]["answers.ini"])
        self.cluster.broken.add("0.4.0")
        rollback = self.cluster.helm

        def helm(namespace, args, rest, input):
            if args[0] == "rollback":
                self.cluster.broken.clear()
            return rollback(namespace, args, rest, input)
        self.cluster.helm = helm
        with self.assertRaisesRegex(InstallError, "0.4.0 runs again with its settings"):
            self.install({"database": {"url": "jdbc:postgresql://other/omb"}}, {"DB_PASSWORD": "wrong"})
        self.assertEqual(before, (self.cluster.secret(), self.cluster.objects[("configmap", "omb-installer")]["data"]["answers.ini"]))
        self.assertEqual("installed", self.state()["status"])

    def test_a_run_that_was_killed(self):
        self.install()
        self.cluster.revisions.append({"revision": 2, "status": "pending-upgrade", "image": "x"})
        self.install(given={})
        self.assertEqual(1, len(self.cluster.commands("rollback omb 1")))
        self.setUp()
        self.install()
        self.cluster.revisions = [{"revision": 1, "status": "pending-install", "image": "x"}]
        self.install(given={})
        self.assertEqual(1, len(self.cluster.commands("uninstall omb")))

    def test_a_killed_run_keeps_the_passwords_of_the_old_pod(self):
        """T-346: no pod starts without a key that its revision needs, also when nothing goes back."""
        class Killed(BaseException):
            """The process ends, thus no code of the installer runs after it."""

        def helm(namespace, args, rest, input):
            if args[0] not in ("upgrade", "rollback"):
                return helm_of_the_cluster(namespace, args, rest, input)
            seen.append((args[0], self.cluster.secret()))
            if killed and args[0] == "upgrade":
                self.cluster.revisions.append({"revision": 2, "status": "pending-upgrade", "image": "0.4.0"})
                raise Killed
            self.assertEqual(args[0] == "upgrade", "--wait" in args)
            return helm_of_the_cluster(namespace, args, rest, input)
        answers = Answers.parse("[database]\nurl = jdbc:postgresql://db/omb\n[user anna]\nrole = operator\n")
        self.installer().install(answers, {"DB_PASSWORD": "d", "ADMIN_PASSWORD": "a", "WEB_USER_ANNA_PASSWORD": "x"}, yes=True)
        old, seen, killed = self.cluster.secret(), [], True
        helm_of_the_cluster, self.cluster.helm = self.cluster.helm, helm
        answers.users.clear()
        with self.assertRaises(Killed):
            self.installer().install(answers, {"ADMIN_PASSWORD": "new"}, yes=True)
        killed = False
        self.installer().install(answers, {}, yes=True)
        self.assertEqual(["upgrade", "rollback", "upgrade"], [verb for verb, _ in seen])
        for _, secret in seen:
            self.assertEqual(set(old), set(secret))
            self.assertNotEqual(old["OMB_ADMIN_PASSWORD_HASH"], secret["OMB_ADMIN_PASSWORD_HASH"])
        self.assertEqual({"OMB_ADMIN_PASSWORD_HASH"}, set(old) - {"OMB_WEB_USER_ANNA_PASSWORD_HASH"} - {k8s.DATABASE})
        self.assertNotIn("OMB_WEB_USER_ANNA_PASSWORD_HASH", self.cluster.secret())
        self.assertEqual("installed", self.state()["status"])


class KubernetesBrandingTest(ClusterTest):
    """T-324 and T-328: each branding file is in its own ConfigMap, and it goes back together with the Helm release."""

    FILES = {"branding.yml": b"omb:\n  branding:\n    logo: logo.png\n", "logo.png": b"\x89PNG\xff"}

    def branded(self, **files):
        answers = Answers(EXTERNAL)
        answers.branding = dict(self.FILES, **files)
        self.installer().install(answers, PASSWORDS, yes=True)

    def stored(self):
        return self.installer(context="prod").saved_branding()

    def maps(self):
        """The ConfigMaps of the branding with the names of their files."""
        return {name: sorted(item["binaryData"]) for (kind, name), item in self.cluster.objects.items()
                if kind == "configmap" and name.startswith("omb-branding")}

    def test_the_chart_mounts_the_files(self):
        self.branded()
        values = self.values()
        logo = k8s.file_map("omb-branding", "logo.png")
        self.assertEqual({"existingConfigMap": "omb-branding", "existingConfigMaps": [logo]}, values["branding"])
        self.assertEqual({"omb-branding": ["branding.yml"], logo: ["logo.png"]}, self.maps())
        self.assertRegex(logo, "^omb-branding-[0-9a-f]{10}$")
        self.assertEqual(self.FILES, self.stored())
        self.branded(**{"logo.png": b"new"})
        self.assertNotEqual(values["podAnnotations"], self.values()["podAnnotations"])
        self.release("0.5.0")
        self.installer().update(yes=True)
        self.assertEqual(values["branding"], self.values()["branding"])

    def test_a_failure_brings_the_old_files_back(self):
        self.branded()
        helm = self.cluster.helm

        def refuse_new_branding(namespace, args, rest, input):
            if args[0] == "upgrade":
                self.cluster.broken.add("0.4.0")
            if args[0] == "rollback":
                self.cluster.broken.clear()
            return helm(namespace, args, rest, input)
        self.cluster.helm = refuse_new_branding
        with self.assertRaisesRegex(InstallError, "0.4.0 runs again with its settings"):
            self.branded(**{"logo.png": b"new"})
        self.assertEqual(self.FILES, self.stored())

    def test_no_folder_removes_the_files(self):
        self.branded()
        self.install()
        self.assertNotIn("branding", self.values())
        self.assertEqual({}, self.maps())

    def test_the_sum_of_the_files_can_be_more_than_one_config_map(self):
        fonts = {"a.woff2": b"a" * 1024 * 1024, "b.woff2": b"b" * 1024 * 1024}
        self.branded(**fonts)
        self.assertEqual(dict(self.FILES, **fonts), self.stored())
        self.assertEqual(4, len(self.maps()))
        # A file that is no longer necessary goes away.
        self.branded()
        self.assertEqual(2, len(self.maps()))

    def test_a_file_that_is_too_large_for_a_config_map(self):
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.branded(**{"branding.yml": b"#" * (1024 * 1024 + 1)})
        self.assertIn("branding.yml has more than 1024 KB", self.terminal.output())
        self.assertEqual({}, self.maps())

    def old_layout(self):
        """Version 0.5.0 kept all files in one ConfigMap, without the label of the branding."""
        self.branded()
        for name in self.maps():
            del self.cluster.objects[("configmap", name)]
        self.cluster.objects[("configmap", "omb-branding")] = {
            "metadata": {"name": "omb-branding", "labels": {"app.kubernetes.io/instance": "omb"}},
            "binaryData": k8s.encoded(self.FILES)}

    def test_an_update_from_one_config_map_with_all_files(self):
        self.old_layout()
        self.release("0.5.1")
        self.installer().update(yes=True)
        self.assertEqual({"omb-branding": ["branding.yml"], k8s.file_map("omb-branding", "logo.png"): ["logo.png"]}, self.maps())
        self.assertEqual(self.FILES, self.stored())

    def test_a_failed_update_brings_the_one_config_map_back(self):
        self.old_layout()
        self.release("0.5.1")
        self.cluster.broken.add("0.5.1")
        with self.assertRaisesRegex(InstallError, "0.4.0 runs again with its settings"):
            self.installer().update(yes=True)
        self.assertEqual({"omb-branding": ["branding.yml", "logo.png"]}, self.maps())

    def test_uninstall(self):
        self.branded()
        self.installer().uninstall(yes=True)
        self.assertEqual(self.FILES, self.stored())
        self.installer(FakeTerminal(["y", "delete"])).uninstall(delete_data=True)
        self.assertEqual({}, self.maps())


class KubernetesUpdateTest(ClusterTest):
    """T-309: the update."""

    def setUp(self):
        super().setUp()
        self.cluster.resources = OPERATOR
        self.install({"database": {"type": "cloudnativepg"}})
        self.release("0.5.0")

    def update(self, **options):
        self.installer().update(yes=True, **options)

    def test_a_dump_and_the_new_version(self):
        before = self.cluster.secret()
        self.update()
        self.assertEqual(("0.5.0", "installed"), (self.state()["completed"], self.state()["status"]))
        self.assertEqual("0.5.0@" + DIGEST, self.values()["image"]["tag"])
        self.assertEqual(before, self.cluster.secret())
        self.assertEqual(1, len([f for f in os.listdir(self.folder) if re.fullmatch(r"omb-before-update-from-0\.4\.0-to-0\.5\.0-.*\.dump", f)]))

    def test_a_failure_goes_back(self):
        self.cluster.broken.add("0.5.0")
        with self.assertRaisesRegex(InstallError, "helm reports: UPGRADE FAILED: not ready. context deadline exceeded. Version 0.4.0 runs again"):
            self.update()
        self.assertEqual(("0.4.0", "0.4.0", "installed"), tuple(self.state()[k] for k in ("version", "completed", "status")))
        self.assertTrue(self.installer().status())

    def test_ctrl_c_goes_back(self):
        self.cluster.interrupt = True
        with self.assertRaisesRegex(InstallError, "stopped. Version 0.4.0 runs again"):
            self.update()
        self.assertEqual(1, len(self.cluster.commands("rollback omb 1")))

    def test_a_dump_that_fails_changes_nothing(self):
        self.cluster.dump_code = 1
        with self.assertRaisesRegex(InstallError, "no space left. Nothing changed"):
            self.update()
        self.assertEqual((1, "installed"), (len(self.cluster.revisions), self.state()["status"]))
        self.assertEqual(["release.json"], os.listdir(self.folder))

    def test_refusals(self):
        with self.assertRaisesRegex(InstallError, "omb-install update"):
            self.install({"database": {"type": "cloudnativepg"}}, {})
        self.release("0.3.0")
        with self.assertRaisesRegex(InstallError, "--allow-older"):
            self.update()
        self.release("0.4.0")
        self.update()
        self.assertIn("already installed", self.terminal.output())
        self.assertEqual(1, len(self.cluster.revisions))


class KubernetesUninstallTest(ClusterTest):
    """T-310: uninstall keeps the data, or deletes it after a second confirmation."""

    def setUp(self):
        super().setUp()
        self.cluster.resources = OPERATOR
        self.install({"database": {"type": "cloudnativepg"}})

    def test_the_database_stays(self):
        self.installer().uninstall(yes=True)
        self.assertEqual({(OPERATOR, "omb-db"), ("configmap", "omb-installer")}, set(self.cluster.objects))
        self.assertFalse(self.installer().status())
        with self.assertRaisesRegex(InstallError, "missing passwords: ADMIN_PASSWORD"):
            self.install({"database": {"type": "cloudnativepg"}}, {})
        self.install({"database": {"type": "cloudnativepg"}})
        self.assertEqual("installed", self.state()["status"])

    def test_delete_data(self):
        with self.assertRaisesRegex(InstallError, "needs a terminal"):
            self.installer().uninstall(yes=True, delete_data=True)
        self.installer(FakeTerminal(["y", "no"])).uninstall(delete_data=True)
        self.assertIn(("secret", "omb-credentials"), self.cluster.objects)
        self.installer(FakeTerminal(["y", "delete"])).uninstall(delete_data=True)
        self.assertEqual({}, self.cluster.objects)
        with self.assertRaisesRegex(InstallError, "installed nothing"):
            self.installer().uninstall(yes=True)


class KubernetesCommandLineTest(unittest.TestCase):
    """T-307: the options."""

    def test_wrong_combinations(self):
        for argv in (["install", "--kubernetes", "--host", "a"], ["status", "--namespace", "x"], ["check", "--context", "x"]):
            with self.subTest(argv), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                omb_install.arguments(argv)
        self.assertEqual("mq", omb_install.arguments(["install", "--kubernetes", "--namespace", "mq"]).namespace)


if __name__ == "__main__":
    unittest.main()
