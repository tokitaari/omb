"""Tests of the bridge host playbook dev/testlab/bridge.yml (T-268).

The tests read the YAML files. The lint test needs ansible-lint and uses the collection of this
checkout.
Run with: python3 -m unittest discover -s dev/testlab/tests
"""
import os
import shutil
import subprocess
import tempfile
import unittest

import yaml

HERE = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))


def load(name):
    with open(os.path.join(HERE, name)) as f:
        return yaml.safe_load(f)


def names(tasks):
    return [t["name"] for t in tasks]


def module(task):
    return next(k for k in task if "." in k and k not in ("ansible.builtin.include_tasks",))


class BridgePlaybookTest(unittest.TestCase):
    """T-268: the playbook removes the old installation completely and in the correct order."""

    def test_uninstall_stops_the_services_before_it_removes_network_and_volume(self):
        tasks = load("tasks/uninstall.yml")
        order = names(tasks)
        stop = tasks[0]
        self.assertEqual(["omb.service", "rabbitmq.service", "registry.service", "omb-postgres-backup.timer",
                          "omb-postgres.service", "omb-network.service", "omb-postgres-volume.service"], stop["loop"])
        self.assertLess(order.index("Stop the services of the bridge"), order.index("Remove the network"))
        self.assertLess(order.index("Stop the services of the bridge"), order.index("Remove the database volume"))
        self.assertLess(order.index("Remove all faults"),
                        order.index("Remove the units, the configuration, the backups and the files of the test lab"))

    def test_uninstall_removes_all_files_of_the_role_and_the_test_lab(self):
        files = next(t for t in load("tasks/uninstall.yml") if t["name"].startswith("Remove the units"))["loop"]
        for path in ("/etc/containers/systemd/omb.container", "/etc/containers/systemd/omb.network",
                     "/etc/containers/systemd/omb-postgres.container", "/etc/containers/systemd/omb-postgres.volume",
                     "/etc/omb", "/usr/local/sbin/omb-netfault", "/etc/sudoers.d/omb-netfault",
                     "{{ testlab_state_file }}"):
            self.assertIn(path, files)

    def test_uninstall_removes_what_the_rhel_vm_test_leaves(self):
        tasks = {t["name"]: t for t in load("tasks/uninstall.yml")}
        files = tasks["Remove the units, the configuration, the backups and the files of the test lab"]["loop"]
        for path in ("/etc/containers/systemd/rabbitmq.container", "/etc/containers/systemd/registry.container",
                     "/etc/containers/registries.conf.d/50-e2e.conf", "/var/lib/omb-testlab/release"):
            self.assertIn(path, files)
        self.assertEqual(["omb", "omb-postgres", "rabbitmq", "registry"], tasks["Remove the containers"]["loop"])

    def test_sudo_rule_and_clock_for_every_load_test(self):
        play = load("bridge.yml")[0]
        task = next(t for t in play["tasks"] if t["name"] == "Prepare the host for the load test")
        self.assertIn("testlab_sudo_rule", task["when"])
        names = [t["name"] for t in load("tasks/loadtest-host.yml")]
        self.assertIn("Let the load test use sudo without a password for the helper, systemctl and journalctl", names)
        self.assertIn("Let chrony correct the clock immediately after a pause of the VM", names)

    def test_uninstall_keeps_the_image_of_a_reinstall_of_the_same_version(self):
        task = next(t for t in load("tasks/uninstall.yml") if t["name"] == "Remove the image of the old version")
        self.assertIn("testlab_old_version != testlab_version or testlab_purge | bool", task["when"])

    def test_database_reset_also_stops_the_volume_service(self):
        stop = load("tasks/reset-database.yml")[0]
        self.assertEqual(["omb-postgres.service", "omb-postgres-volume.service"], stop["loop"])

    def test_actions_and_their_tasks(self):
        play = load("bridge.yml")[0]
        tasks = {t["name"]: t for t in play["tasks"]}
        self.assertIn("testlab_action in ['install', 'uninstall', 'start', 'stop', 'reset', 'rhel-prepare']",
                      tasks["Check the action"]["ansible.builtin.assert"]["that"])
        self.assertEqual("tokitaari.omb.omb_rhel",
                         tasks["Install the bridge with the role omb_rhel of the release"]
                         ["ansible.builtin.include_role"]["name"])
        self.assertEqual("testlab_action in ['install', 'start', 'reset']", tasks["Wait until the bridge is ready"]["when"])
        order = names(play["tasks"])
        self.assertLess(order.index("Wait until the bridge is ready"), order.index("Write the state file"))

    def test_fault_helper_gets_the_broker_address_and_a_checked_sudo_rule(self):
        tasks = {t["name"]: t for t in load("tasks/netfault.yml")}
        conf = tasks["Give the helper the address of the broker host"]["ansible.builtin.copy"]
        self.assertEqual("OMB_NETFAULT_HOST={{ testlab_broker_address }}\n", conf["content"])
        self.assertIn("ansible.builtin.reboot", tasks["Restart the VM when tc netem is missing"])
        tasks = {t["name"]: t for t in load("tasks/loadtest-host.yml")}
        sudo = tasks["Let the load test use sudo without a password for the helper, systemctl and journalctl"]
        self.assertEqual("visudo -cf %s", sudo["ansible.builtin.copy"]["validate"])

    def test_state_file_has_version_scenario_and_profile(self):
        task = load("tasks/state.yml")[1]
        self.assertEqual({"version", "scenario", "profile", "installed", "commit"}, set(task["vars"]["testlab_state"]))
        self.assertEqual("0644", task["ansible.builtin.copy"]["mode"])

    @unittest.skipUnless(shutil.which("ansible-lint"), "ansible-lint not installed")
    def test_ansible_lint_production_profile(self):
        collections = tempfile.mkdtemp()
        os.makedirs(os.path.join(collections, "ansible_collections", "tokitaari"))
        os.symlink(os.path.join(REPO, "deploy", "ansible"),
                   os.path.join(collections, "ansible_collections", "tokitaari", "omb"))
        env = dict(os.environ, ANSIBLE_COLLECTIONS_PATH=collections)
        result = subprocess.run(["ansible-lint", "bridge.yml", "tasks"], cwd=HERE, env=env,
                                capture_output=True, text=True)
        shutil.rmtree(collections)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
