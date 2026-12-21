"""Dry-run tests of the broker host script dev/testlab/brokers.sh (T-267).

The tests need only bash. With OMB_TESTLAB_DRY_RUN=1 the script prints its commands.
Run with: python3 -m unittest discover -s dev/testlab/tests
"""
import os
import subprocess
import unittest

SCRIPT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "brokers.sh"))
COMPOSE = "docker compose -f docker-compose.yml -f dev/loadtest/compose.loadtest.yml --profile servicebus"


def run(*args, check=True):
    env = dict(os.environ, OMB_TESTLAB_DRY_RUN="1")
    result = subprocess.run(["bash", SCRIPT] + list(args), env=env, capture_output=True, text=True, timeout=30)
    if check and result.returncode != 0:
        raise AssertionError("exit %d: %s%s" % (result.returncode, result.stdout, result.stderr))
    return result


def commands(result):
    return [line[2:] for line in result.stdout.splitlines() if line.startswith("+ ")]


class BrokerScriptTest(unittest.TestCase):
    """T-267: the broker host script makes the correct commands."""

    def test_up_starts_the_stack_and_creates_the_shares(self):
        self.assertEqual([COMPOSE + " up -d", "dev/loopback-setup.sh"], commands(run("up")))

    def test_up_with_keycloak(self):
        self.assertEqual([COMPOSE + " --profile keycloak up -d", "dev/loopback-setup.sh"],
                         commands(run("up", "--keycloak")))

    def test_clean_empties_shares_queues_and_the_service_bus_emulator(self):
        cmds = commands(run("clean"))
        self.assertEqual(COMPOSE + " up -d", cmds[0])
        self.assertIn(COMPOSE + " exec -T samba sh -c find /loopback -mindepth 2 -delete", cmds)
        mq = [c for c in cmds if "runmqsc" in c][0]
        for queue in ("ibm_to_DPCU1", "ibm_dlq_to_DPCU1", "ibm_dlq_from_DPCU1"):
            self.assertIn("CLEAR QLOCAL('%s')" % queue, mq)
        # An alias queue cannot be cleared. Its messages are in ibm_to_DPCU1.
        self.assertNotIn("ibm_from_DPCU1", mq)
        for queue in ("rabbit_from_DPCU2", "rabbit_dlq_DPCU2"):
            self.assertIn("DELETE http://localhost:15672/api/queues/%2F/" + queue + "/contents", cmds)
        self.assertEqual(COMPOSE + " up -d --force-recreate servicebus-sql servicebus", cmds[-1])

    def test_verify_deletes_only_the_check_files(self):
        cmds = commands(run("verify"))
        self.assertEqual("dev/loopback-setup.sh --verify", cmds[0])
        self.assertIn("find /loopback -type f", cmds[1])
        self.assertIn("grep -lxE 'loopback-DPCU[0-9]+-[0-9]+-[0-9]+'", cmds[1])

    def test_down_deletes_the_files_and_the_volumes(self):
        cmds = commands(run("down"))
        self.assertEqual([COMPOSE + " exec -T samba sh -c find /loopback -mindepth 1 -delete",
                          COMPOSE + " --profile keycloak down -v"], cmds)

    def test_run_makes_the_timetable_and_starts_the_load_test(self):
        result = run("run", "--name", "network-check", "--duration", "20m", "--vm", "omb-vm",
                     "--plan", "--duration", "20m", "--seed", "1")
        cmds = commands(result)
        self.assertEqual("python3 dev/loadtest/faultplan.py --duration 20m --seed 1 > "
                         "target/testlab/network-check-plan.txt", cmds[0])
        self.assertTrue(cmds[1].endswith("python3 dev/loadtest/loadtest.py --name network-check --duration 20m "
                                         "--vm omb-vm --failures target/testlab/network-check-plan.txt"), cmds[1])

    def test_run_with_a_fixed_plan_makes_no_timetable(self):
        cmds = commands(run("run", "--name", "failures", "--failures", "dev/testlab/plans/failures-vm.txt"))
        self.assertEqual(1, len(cmds))
        self.assertTrue(cmds[0].endswith("python3 dev/loadtest/loadtest.py --name failures --failures "
                                         "dev/testlab/plans/failures-vm.txt"), cmds[0])

    def test_api_run_starts_the_api_load_when_the_traffic_begins(self):
        out = run("run", "--name", "api", "--duration", "20m", "--api", "--base", "http://vm:8080", "--duration", "900")
        cmds = commands(out)
        self.assertEqual("python3 dev/loadtest/loadtest.py --name api --duration 20m > target/testlab/api.log 2>&1 &",
                         cmds[0])
        self.assertIn("wait for traffic-begin in target/testlab/api.log", out.stdout)
        self.assertEqual("python3 dev/loadtest/apiload.py --base http://vm:8080 --duration 900 "
                         "--out target/testlab/api-requests", cmds[1])

    def test_background_api_run_starts_the_script_again_in_the_background(self):
        cmds = commands(run("run", "--background", "--name", "api", "--api", "--duration", "900"))
        self.assertEqual("nohup bash dev/testlab/brokers.sh run --name api --api --duration 900 > "
                         "target/testlab/api-run.log 2>&1 &", cmds[0])

    def test_background_run_writes_a_log(self):
        cmds = commands(run("run", "--background", "--name", "network-12h", "--plan", "--seed", "7"))
        self.assertEqual("nohup python3 dev/loadtest/loadtest.py --name network-12h --failures "
                         "target/testlab/network-12h-plan.txt > target/testlab/network-12h.log 2>&1 &", cmds[1])

    def test_a_change_of_the_script_during_a_run_has_no_effect(self):
        # bash reads a script while it runs. The last line must call main and exit on the same line.
        with open(SCRIPT) as f:
            lines = f.read().rstrip().splitlines()
        self.assertEqual('main "$@"; exit $?', lines[-1])

    def test_run_without_plan_and_unknown_commands_are_refused(self):
        self.assertEqual(2, run("run", check=False).returncode)
        self.assertEqual(2, run("run", "--name", "x", "--plan", check=False).returncode)
        self.assertEqual(2, run("explode", check=False).returncode)


if __name__ == "__main__":
    unittest.main()
