"""Unit tests of the test scenario installer dev/testlab/testlab.py (T-260 to T-266).

The tests use a fake command runner. They need Python 3.9 or later and PyYAML, but no SSH, Docker
or Ansible.
Run with: python3 -m unittest discover -s dev/testlab/tests
"""
import json
import os
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import testlab  # noqa: E402

TAGS = ["0.1.0", "0.2.0", "0.2.1", "0.3.7", "0.3.8", "0.3.9", "0.3.10-rc1", "latest"]


def write(folder, name, text):
    path = os.path.join(folder, name)
    with open(path, "w") as f:
        f.write(textwrap.dedent(text))
    return path


class Result:
    def __init__(self, returncode=0, stdout="", stderr=""):
        self.returncode, self.stdout, self.stderr = returncode, stdout, stderr


class FakeRunner:
    """Records each command. Gives the answer of the first rule whose text is in the command."""

    def __init__(self, rules=None):
        self.rules = rules or []
        self.calls = []
        self.vars = []

    def run(self, cmd, cwd=None, input=None, check=True, capture=True, env=None):
        text = " ".join(cmd)
        self.calls.append(text)
        if cmd[0] == "ansible-playbook":
            for i, arg in enumerate(cmd):
                if arg == "-e" and cmd[i + 1].endswith("testlab-vars.json"):
                    with open(cmd[i + 1][1:]) as f:
                        self.vars.append(json.load(f))
        for needle, result in self.rules:
            if needle in text:
                if check and result.returncode != 0:
                    raise testlab.CommandError(cmd, result)
                return result
        return Result()

    def steps(self):
        """The calls as short names: brokers <command>, ansible <action>, state, sync."""
        names = []
        actions = iter(v["testlab_action"] for v in self.vars)
        for call in self.calls:
            if "[l]oadtest[.]py" in call:
                names.append("active")
            elif "brokers.sh" in call:
                names.append("brokers " + call.split("brokers.sh ")[1].split()[0])
            elif call.startswith("ansible-playbook"):
                names.append("ansible " + next(actions))
            elif testlab.STATE_FILE in call:
                names.append("state")
            elif "tar" in call and "git ls-files" in call:
                names.append("sync")
        return names


def state(version="0.3.9", scenario="network-fault", profile="mac-utm"):
    return Result(stdout=json.dumps({"version": version, "scenario": scenario, "profile": profile}))


class ProfileTest(unittest.TestCase):
    """T-260: a profile names the bridge host and the broker host. Wrong profiles are refused."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()

    def test_ssh_bridge_and_local_brokers(self):
        p = testlab.load_profile(write(self.dir, "mac.yml", """
            bridge: {ssh: omb-vm, address: 192.168.64.5}
            brokers: {host: local, address: 192.168.64.1}
        """))
        self.assertEqual(("omb-vm", None, "192.168.64.5", "ask"),
                         (p.bridge_ssh, p.bridge_container, p.bridge_address, p.become))
        self.assertIsNone(p.brokers_ssh)
        self.assertEqual("192.168.64.1", p.brokers_address)
        self.assertEqual("mac", p.name)
        # Without a value, the broker host reaches the bridge over SSH with the bridge address.
        self.assertEqual("192.168.64.5", p.bridge_ssh_from_brokers)

    def test_broker_vm_over_ssh(self):
        p = testlab.load_profile(write(self.dir, "vm.yml", """
            bridge: {ssh: omb-bridge, address: 10.0.0.11, become: none, ssh-from-brokers: tester@10.0.0.11}
            brokers: {ssh: omb-brokers, address: 10.0.0.12, dir: /home/tester/omb-testlab}
            ansible-vars: {omb_http_port: 8090}
        """))
        self.assertEqual(("omb-brokers", "/home/tester/omb-testlab"), (p.brokers_ssh, p.brokers_dir))
        self.assertEqual("none", p.become)
        self.assertEqual("tester@10.0.0.11", p.bridge_ssh_from_brokers)
        self.assertEqual({"omb_http_port": 8090}, p.ansible_vars)

    def test_container_bridge_needs_no_password(self):
        p = testlab.load_profile(write(self.dir, "c.yml", """
            bridge: {container: omb-vm}
            brokers: {host: local, address: 172.17.0.1}
        """))
        self.assertEqual(("omb-vm", "none"), (p.bridge_container, p.become))

    def test_wrong_profiles_are_refused_with_the_reason(self):
        cases = {
            "bridge: {address: 1.2.3.4}\nbrokers: {host: local, address: 1.2.3.1}": "bridge: set ssh or container",
            "bridge: {ssh: a, container: b, address: 1.2.3.4}\nbrokers: {host: local, address: x}": "not both",
            "bridge: {ssh: a}\nbrokers: {host: local, address: x}": "bridge: address",
            "bridge: {ssh: a, address: b}\nbrokers: {host: local}": "brokers: address",
            "bridge: {ssh: a, address: b}\nbrokers: {address: x}": "brokers: set host: local or ssh",
            "bridge: {ssh: a, address: b, become: maybe}\nbrokers: {host: local, address: x}": "become",
            "bridge: {ssh: a, address: b}\nbrokers: {host: local, address: x}\nextra: 1": "unknown key extra",
            "- a list": "a mapping",
        }
        for text, reason in cases.items():
            with self.subTest(text=text):
                with self.assertRaises(testlab.ConfigError) as error:
                    testlab.load_profile(write(self.dir, "bad.yml", text))
                self.assertIn(reason, str(error.exception))

    def test_profile_lookup_order(self):
        home = tempfile.mkdtemp()
        os.makedirs(os.path.join(home, ".omb-testlab"))
        own = write(os.path.join(home, ".omb-testlab"), "mac-utm.yml", "x: 1")
        self.assertEqual(own, testlab.find_profile("mac-utm", home))
        self.assertTrue(testlab.find_profile("broker-vm", home).endswith("dev/testlab/profiles/broker-vm.yml"))
        self.assertEqual(own, testlab.find_profile(own, home))
        with self.assertRaises(testlab.ConfigError):
            testlab.find_profile("nothing", home)

    def test_example_profiles_load(self):
        for name in ("mac-utm", "broker-vm", "container"):
            with self.subTest(name=name):
                testlab.load_profile(testlab.find_profile(name, tempfile.mkdtemp()))


class ScenarioTest(unittest.TestCase):
    """T-261: the scenarios of the first version are loopback and network-fault."""

    def test_list(self):
        names = [s.name for s in testlab.list_scenarios()]
        self.assertEqual(["loopback", "network-fault"], names)
        for s in testlab.list_scenarios():
            self.assertTrue(s.description)
            self.assertEqual("dev/netfault/omb-vm-vars.yml", s.bridge_vars)
            self.assertEqual("0.3.8", s.minimum_version)

    def test_only_network_fault_needs_the_fault_helper(self):
        self.assertFalse(testlab.load_scenario("loopback").netfault)
        self.assertTrue(testlab.load_scenario("network-fault").netfault)

    def test_network_fault_has_a_check_and_a_full_run(self):
        run = testlab.load_scenario("network-fault").run
        self.assertEqual("check", run["default"])
        self.assertEqual("20m", run["modes"]["check"]["duration"])
        self.assertEqual("12h", run["modes"]["full"]["duration"])
        self.assertNotRegex(" ".join(map(str, run["modes"]["check-basic"]["plan"])), "delay|loss|rate")

    def test_unknown_scenario(self):
        with self.assertRaises(testlab.ConfigError) as error:
            testlab.load_scenario("soak")
        self.assertIn("loopback, network-fault", str(error.exception))


class VersionTest(unittest.TestCase):
    """T-262: the default version is the newest release. Unknown and too old versions are refused."""

    def test_newest_release_by_semantic_version(self):
        self.assertEqual("0.3.9", testlab.choose_version(None, TAGS, "0.3.8"))
        self.assertEqual("0.3.10", testlab.choose_version(None, TAGS + ["0.3.10"], "0.3.8"))

    def test_requested_version(self):
        self.assertEqual("0.3.8", testlab.choose_version("0.3.8", TAGS, "0.3.8"))

    def test_refused_versions(self):
        for version, reason in (("0.3.7", "needs 0.3.8 or later"), ("0.4.0", "no release 0.4.0"),
                                ("latest", "not a version")):
            with self.subTest(version=version):
                with self.assertRaises(testlab.ConfigError) as error:
                    testlab.choose_version(version, TAGS, "0.3.8")
                self.assertIn(reason, str(error.exception))


class InstallPlanTest(unittest.TestCase):
    """T-263: the installer keeps a matching installation and reinstalls on each change."""

    def test_same_version_scenario_and_profile_is_kept(self):
        self.assertEqual("keep", testlab.install_plan(
            {"version": "0.3.9", "scenario": "loopback", "profile": "mac"}, "0.3.9", "loopback", "mac", False)[0])

    def test_changes_give_a_reinstall_with_the_reason(self):
        installed = {"version": "0.3.8", "scenario": "loopback", "profile": "mac"}
        cases = [
            (None, "0.3.9", "loopback", "mac", False, "no installation of the test lab"),
            (installed, "0.3.9", "loopback", "mac", False, "version 0.3.8 -> 0.3.9"),
            (installed, "0.3.8", "network-fault", "mac", False, "scenario loopback -> network-fault"),
            (installed, "0.3.8", "loopback", "vm", False, "profile mac -> vm"),
            (installed, "0.3.8", "loopback", "mac", True, "--reinstall"),
        ]
        for current, version, scenario, profile, reinstall, reason in cases:
            with self.subTest(reason=reason):
                plan, why = testlab.install_plan(current, version, scenario, profile, reinstall)
                self.assertEqual("reinstall", plan)
                self.assertIn(reason, why)


class LabTestCase(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.home = tempfile.mkdtemp()
        self.out = []

    def lab(self, rules, profile_text=None):
        path = write(self.dir, "mac-utm.yml", profile_text or """
            bridge: {ssh: omb-vm, address: 192.168.64.5}
            brokers: {host: local, address: 192.168.64.1}
        """)
        self.runner = FakeRunner(rules)
        lab = testlab.Lab(testlab.load_profile(path), self.runner, work=self.dir, tags=TAGS,
                          ask_password=lambda: "secret", say=self.out.append)
        lab.prepare_release = lambda version: self.dir
        return lab


class InstallTest(LabTestCase):
    """T-264: install, reinstall on a version change, cleanup and uninstall run their steps in order."""

    def test_version_change_uninstalls_cleans_and_installs_the_new_version(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.8", profile="mac-utm"))])
        lab.install("network-fault", "0.3.9")
        self.assertEqual(["active", "state", "ansible uninstall", "brokers up", "brokers clean",
                          "ansible install", "brokers verify"], self.runner.steps())
        uninstall, install = self.runner.vars
        self.assertEqual("0.3.8", uninstall["testlab_old_version"])
        self.assertEqual("0.3.9", install["omb_version"])
        self.assertEqual("192.168.64.1", install["omb_netfault_broker_host"])
        self.assertEqual("192.168.64.1", install["testlab_broker_address"])
        self.assertTrue(install["testlab_netfault"])
        self.assertEqual("network-fault", install["testlab_scenario"])
        self.assertTrue(any("version 0.3.8 -> 0.3.9" in line for line in self.out))

    def test_without_state_a_manual_installation_is_removed_first(self):
        lab = self.lab([(testlab.STATE_FILE, Result(1, "", "No such file"))])
        lab.install("loopback", None)
        self.assertEqual(["active", "state", "ansible uninstall", "brokers up", "brokers clean",
                          "ansible install", "brokers verify"], self.runner.steps())
        self.assertFalse(self.runner.vars[1]["testlab_netfault"])
        self.assertEqual("0.3.9", self.runner.vars[1]["omb_version"])

    def test_a_matching_installation_is_only_started_and_checked(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9", "network-fault", "mac-utm"))])
        lab.install("network-fault", "0.3.9")
        self.assertEqual(["active", "state", "brokers up", "ansible start", "brokers verify"],
                         self.runner.steps())

    def test_the_playbook_gets_the_vars_of_the_release_and_one_password_file(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.8"))])
        lab.install("network-fault", "0.3.9")
        playbooks = [c for c in self.runner.calls if c.startswith("ansible-playbook")]
        self.assertEqual(2, len(playbooks))
        for call in playbooks:
            self.assertIn("dev/testlab/bridge.yml", call)
            self.assertIn("-e @" + os.path.join(self.dir, "dev/netfault/omb-vm-vars.yml"), call)
            self.assertIn("--become-password-file", call)
        self.assertEqual([], [f for f in os.listdir(self.dir) if f.startswith("become")],
                         "the password file is removed after the command")

    def test_profile_ansible_vars_win_over_the_scenario(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.8"))], """
            bridge: {container: omb-vm, address: 172.17.0.2}
            brokers: {host: local, address: 172.17.0.1}
            ansible-vars: {omb_postgres_image: sha256-local, testlab_require_netem: false}
        """)
        lab.install("network-fault", "0.3.9")
        install = self.runner.vars[-1]
        self.assertEqual("sha256-local", install["omb_postgres_image"])
        self.assertFalse(install["testlab_require_netem"])
        call = [c for c in self.runner.calls if c.startswith("ansible-playbook")][-1]
        self.assertNotIn("--become-password-file", call)
        with open(os.path.join(self.dir, "inventory.yml")) as f:
            self.assertIn("community.docker.docker", f.read())

    def test_failed_verify_fails_the_install(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9", "loopback", "mac-utm")),
                        ("brokers.sh verify", Result(1, "FAIL DPCU1"))])
        with self.assertRaises(testlab.CommandError):
            lab.install("loopback", "0.3.9")

    def test_broker_vm_gets_the_files_before_the_first_broker_command(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.8"))], """
            bridge: {ssh: omb-bridge, address: 10.0.0.11}
            brokers: {ssh: omb-brokers, address: 10.0.0.12}
        """)
        lab.install("network-fault", "0.3.9")
        self.assertEqual(["active", "sync", "state"], self.runner.steps()[:3])
        broker_calls = [c for c in self.runner.calls if "brokers.sh" in c]
        for call in broker_calls:
            self.assertTrue(call.startswith("ssh -o BatchMode=yes omb-brokers cd omb-testlab && "), call)


class CleanupAndUninstallTest(LabTestCase):

    def test_cleanup_stops_the_bridge_cleans_and_resets_the_database(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9", profile="mac-utm"))])
        lab.cleanup()
        self.assertEqual(["active", "state", "ansible stop", "brokers clean", "brokers up",
                          "ansible reset", "brokers verify"], self.runner.steps())

    def test_cleanup_without_installation_is_refused(self):
        lab = self.lab([(testlab.STATE_FILE, Result(1))])
        with self.assertRaises(testlab.ConfigError):
            lab.cleanup()

    def test_uninstall_removes_bridge_and_brokers(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9"))])
        lab.uninstall()
        self.assertEqual(["active", "state", "ansible uninstall", "brokers down"], self.runner.steps())
        self.assertEqual("0.3.9", self.runner.vars[0]["testlab_old_version"])

    def test_uninstall_bridge_only_keeps_the_brokers(self):
        lab = self.lab([(testlab.STATE_FILE, Result(1))])
        lab.uninstall(bridge_only=True)
        self.assertEqual(["active", "state", "ansible uninstall"], self.runner.steps())


class RunLockTest(LabTestCase):
    """T-265: no change while a load test runs on the broker host, unless --force."""

    ACTIVE = ("[l]oadtest[.]py", Result(0, "4711 python3 dev/loadtest/loadtest.py --name network-12h\n"))

    def test_install_cleanup_uninstall_and_run_are_refused_during_a_run(self):
        for action in (lambda lab: lab.install("loopback", "0.3.9"), lambda lab: lab.cleanup(),
                       lambda lab: lab.uninstall(), lambda lab: lab.run("loopback", None)):
            lab = self.lab([self.ACTIVE, (testlab.STATE_FILE, state("0.3.8"))])
            with self.assertRaises(testlab.ConfigError) as error:
                action(lab)
            self.assertIn("4711", str(error.exception))
            self.assertIn("--force", str(error.exception))
            self.assertEqual(["active"], self.runner.steps())

    def test_force_skips_the_check(self):
        lab = self.lab([self.ACTIVE, (testlab.STATE_FILE, state("0.3.8"))])
        lab.uninstall(force=True)
        self.assertNotIn("active", self.runner.steps())

    def test_the_check_finds_a_real_load_test_process_but_not_itself(self):
        lab = testlab.Lab(testlab.load_profile(write(self.dir, "p.yml", """
            bridge: {ssh: omb-vm, address: 192.168.64.5}
            brokers: {host: local, address: 192.168.64.1}
        """)), testlab.Runner(), work=self.dir, tags=TAGS, say=self.out.append)
        sleeper = subprocess.Popen(["bash", "-c", "exec -a 'python3 dev/loadtest/loadtest.py --name t' sleep 30"])
        try:
            # bash needs a moment to start the process with the new name.
            for _ in range(50):
                out = lab.active_runs()
                if "%d python3" % sleeper.pid in out:
                    break
                time.sleep(0.1)
            self.assertIn("%d python3 dev/loadtest/loadtest.py --name t" % sleeper.pid, out)
            self.assertNotRegex(out, "grep|ps ax")
        finally:
            sleeper.kill()
            sleeper.wait()
        self.assertNotIn("%d python3" % sleeper.pid, lab.active_runs())

    def test_status_shows_the_run(self):
        lab = self.lab([self.ACTIVE, (testlab.STATE_FILE, state("0.3.9"))])
        lab.status()
        text = "\n".join(self.out)
        self.assertIn("0.3.9", text)
        self.assertIn("network-fault", text)
        self.assertIn("4711", text)


class RunTest(LabTestCase):
    """T-266: run starts the test of the installed scenario with the values of the profile."""

    def test_run_needs_the_installed_scenario(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9", "loopback"))])
        with self.assertRaises(testlab.ConfigError) as error:
            lab.run("network-fault", None)
        self.assertIn("install network-fault", str(error.exception))

    def test_loopback_run_is_the_verify(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9", "loopback"))])
        lab.run("loopback", None)
        self.assertEqual(["active", "state", "brokers verify"], self.runner.steps())

    def test_network_fault_check_on_local_brokers(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9"))])
        lab.run("network-fault", None)
        call = [c for c in self.runner.calls if "brokers.sh run" in c][0]
        self.assertIn("--name network-check --duration 20m --burst-every 0", call)
        self.assertIn("--vm omb-vm --bridge-url http://192.168.64.5:8081", call)
        self.assertIn("--plan --duration 20m --seed 1 --mix delay=1,cut=1,flap=1", call)
        self.assertNotIn("--background", call)

    def test_full_run_on_a_broker_vm_runs_in_the_background(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9", profile="vm"))], """
            bridge: {ssh: omb-bridge, address: 10.0.0.11, ssh-from-brokers: tester@10.0.0.11}
            brokers: {ssh: omb-brokers, address: 10.0.0.12}
        """)
        lab.run("network-fault", "full")
        call = [c for c in self.runner.calls if "brokers.sh run" in c][0]
        self.assertIn("--background", call)
        self.assertIn("--name network-12h --duration 12h", call)
        self.assertIn("--vm tester@10.0.0.11", call)
        self.assertIn("--plan --duration 12h --seed 7", call)

    def test_container_bridge_uses_docker_exec_for_faults(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9"))], """
            bridge: {container: omb-vm, address: 172.17.0.2}
            brokers: {host: local, address: 172.17.0.1}
        """)
        lab.run("network-fault", "check")
        call = [c for c in self.runner.calls if "brokers.sh run" in c][0]
        self.assertIn("--fault-cmd 'docker exec omb-vm'", call)

    def test_unknown_mode(self):
        lab = self.lab([(testlab.STATE_FILE, state("0.3.9"))])
        with self.assertRaises(testlab.ConfigError) as error:
            lab.run("network-fault", "soak")
        self.assertIn("check, check-basic, full", str(error.exception))


if __name__ == "__main__":
    unittest.main()
