"""Unit tests of the network fault steps of the load test (T-236 to T-238).

Run with: python3 -m unittest discover -s dev/loadtest/tests
"""
import csv
import json
import os
import random
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import checker  # noqa: E402
import faultplan  # noqa: E402
import loadtest  # noqa: E402

S = 1_000_000_000


H = loadtest.HELPER

class FakeRecorder:
    def __init__(self, out):
        self.out = out
        self.events = []
        self.rows = []

    def event(self, kind, detail=""):
        self.events.append((kind, detail))

    def row(self, name, header, values):
        self.rows.append((name, dict(zip(header, values))))


class FakeRunner:
    """Records the commands instead of running them on the VM."""

    def __init__(self):
        self.calls = []

    def run(self, *args, **kwargs):
        self.calls.append(list(args))
        return True


class PlanParserTest(unittest.TestCase):
    """T-236 (part 1): the failure plan has network faults with values and bursts."""

    def parse(self, text):
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write(text)
        try:
            return loadtest.parse_plan(f.name)
        finally:
            os.remove(f.name)

    def test_network_faults_bursts_and_old_steps(self):
        steps, bursts = self.parse("# comment\n"
                                   "40m delay link-rabbitmq 8m delay=250ms jitter=50ms\n"
                                   "10m cut link-all 90s\n"
                                   "20m burst all 300\n"
                                   "3m kill rabbitmq 60s\n"
                                   "50m restart omb\n")
        self.assertEqual([(180, "kill", "rabbitmq", 60, {}), (600, "cut", "link-all", 90, {}),
                          (2400, "delay", "link-rabbitmq", 480, {"delay": "250ms", "jitter": "50ms"}),
                          (3000, "restart", "omb", 0, {})], steps)
        self.assertEqual([(1200, 300)], bursts)

    def test_wrong_lines_are_refused(self):
        for line in ("5m cut link-kafka 60s", "5m cut link-rabbitmq", "5m melt link-rabbitmq 60s",
                     "5m burst all", "5m delay link-rabbitmq 60s delay", "5m kill rabbitmq 60s loss=2%",
                     "5m pause omb-postgres 60s", "5m restart omb-postgres"):
            with self.assertRaises(ValueError, msg=line):
                self.parse(line + "\n")

    def test_the_generated_plan_can_be_read(self):
        plan = faultplan.generate(12 * 3600, 11)
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write(faultplan.format_plan(plan))
        try:
            steps, bursts = loadtest.parse_plan(f.name)
        finally:
            os.remove(f.name)
        self.assertEqual(len(plan.faults), len(steps))
        self.assertEqual([(b.at, b.size) for b in plan.bursts], bursts)
        self.assertEqual([(f.at, f.action, f.target) for f in plan.faults], [s[:3] for s in steps])

    def test_plan_bursts_join_the_traffic(self):
        times = checker.traffic_plan(600, 0.0, 0, 0, random.Random(1), extra_bursts=[(100, 5), (300, 2)])
        self.assertEqual([100.0] * 5 + [300.0] * 2, times)


class EmptyPlanTest(unittest.TestCase):
    def test_a_plan_without_steps_is_refused(self):
        """T-248: an empty timetable (for example after a faultplan error) stops the test at once."""
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write("# only a comment\n")
        try:
            with self.assertRaises(ValueError):
                loadtest.parse_plan(f.name)
        finally:
            os.remove(f.name)


class ClockCheckTest(unittest.TestCase):
    """T-253: the load test refuses a bridge host with a clock that differs from this computer."""

    class ClockRunner:
        def __init__(self, offset):
            self.offset = offset
            self.calls = []

        def output(self, *args, **kwargs):
            self.calls.append(list(args))
            if self.offset is None:
                return None
            return "%.3f\n" % (loadtest.time.time() + self.offset)

    def test_the_clock_difference_of_the_bridge_host_is_measured(self):
        runner = self.ClockRunner(-12_240)
        self.assertAlmostEqual(-12_240, loadtest.clock_difference(runner), delta=1)
        self.assertEqual([["date", "+%s.%N"]], runner.calls)
        self.assertIsNone(loadtest.clock_difference(self.ClockRunner(None)))

    def test_a_difference_of_more_than_2_seconds_is_refused(self):
        self.assertIsNone(loadtest.clock_problem(0.4))
        self.assertIsNone(loadtest.clock_problem(None))
        problem = loadtest.clock_problem(-12_240)
        self.assertIn("12240 s behind", problem)
        self.assertIn("chronyc makestep", problem)
        self.assertIn("ahead", loadtest.clock_problem(3))


class FaultStepTest(unittest.TestCase):
    """T-236 (part 2): the steps call the fault helper and systemctl on the VM and log each fault."""

    def setUp(self):
        self.out = tempfile.mkdtemp()
        self.rec = FakeRecorder(self.out)
        self.runner = FakeRunner()
        self.slept = []
        self.chaos = loadtest.Chaos([], self.rec, None, 0, runner=self.runner, sleep=self.slept.append)
        self.chaos.wait_healthy = lambda target: None

    def tearDown(self):
        shutil.rmtree(self.out)

    def test_network_fault_is_applied_for_its_length_and_then_cleared(self):
        self.chaos.step("delay", "link-rabbitmq", 300, {"delay": "250ms", "jitter": "50ms"})
        self.assertEqual([[H, "apply", "rabbitmq", "delay", "300", "delay=250ms", "jitter=50ms"],
                          [H, "clear", "rabbitmq"]], self.runner.calls)
        self.assertEqual([300], self.slept)

    def test_all_links(self):
        self.chaos.step("cut", "link-all", 60, {})
        self.assertEqual([H, "apply", "all", "cut", "60"], self.runner.calls[0])
        self.assertEqual([H, "clear", "all"], self.runner.calls[1])

    def test_each_fault_gets_a_row_in_faults_csv(self):
        self.chaos.step("loss", "link-ibmmq", 120, {"loss": "5%"})
        name, row = self.rec.rows[-1]
        self.assertEqual("faults.csv", name)
        self.assertEqual(("loss", "link-ibmmq", 120, "loss=5%", 1),
                         (row["action"], row["target"], row["length_s"], row["values"], row["ok"]))
        self.assertLessEqual(row["start_ns"], row["end_ns"])

    def test_failed_apply_is_recorded(self):
        self.runner.run = lambda *args, **kw: self.runner.calls.append(list(args)) or args[1] != "apply"
        self.chaos.step("cut", "link-samba", 60, {})
        self.assertIn("chaos-error", [k for k, _ in self.rec.events])
        self.assertEqual(0, self.rec.rows[-1][1]["ok"])

    def test_bridge_in_the_vm_is_restarted_with_systemctl(self):
        bridge = loadtest.RemoteBridge(self.runner, self.rec, "http://vm:8081", ready=lambda url: True)
        self.chaos.bridge = bridge
        self.chaos.step("restart", "omb", 0, {})
        self.assertEqual([["systemctl", "restart", "omb.service"]], self.runner.calls)
        self.runner.calls.clear()
        self.chaos.step("kill", "omb", 15, {})
        self.assertEqual([["systemctl", "kill", "--signal=SIGKILL", "omb.service"], ["systemctl", "stop", "omb.service"],
                          ["systemctl", "start", "omb.service"]], self.runner.calls)
        self.runner.calls.clear()
        self.chaos.step("stop", "omb", 20, {})
        self.assertEqual([["systemctl", "stop", "omb.service"], ["systemctl", "start", "omb.service"]],
                         self.runner.calls)

    def test_database_in_the_vm_is_killed_with_systemctl(self):
        # T-271: the database of the role in the VM. systemd starts it again (Restart=always).
        bridge = loadtest.RemoteBridge(self.runner, self.rec, "http://vm:8081", ready=lambda url: True)
        self.chaos.bridge = bridge
        self.chaos.step("kill", "omb-postgres", 30, {})
        self.assertEqual([["systemctl", "kill", "--signal=SIGKILL", "omb-postgres.service"],
                          ["systemctl", "start", "omb-postgres.service"]], self.runner.calls)
        self.assertEqual([30], self.slept)
        self.assertIn(("omb-ready", ""), self.rec.events)
        self.assertEqual(("kill", "omb-postgres", 1), (self.rec.rows[-1][1]["action"], self.rec.rows[-1][1]["target"],
                                                       self.rec.rows[-1][1]["ok"]))

    def test_cleanup_clears_all_links(self):
        self.chaos.plan = [(60, "cut", "link-all", 30, {})]
        self.chaos.cleanup()
        self.assertEqual([[H, "clear", "all"]], self.runner.calls)

    def test_cleanup_without_network_faults_does_not_call_the_helper(self):
        # T-277: the scenario failures has no fault helper on the bridge host.
        self.chaos.plan = [(60, "kill", "omb-postgres", 30, {})]
        self.chaos.cleanup()
        self.assertEqual([], self.runner.calls)

    def test_helper_is_called_with_its_full_path(self):
        # sudo on Rocky Linux has a secure_path without /usr/local/sbin (T-246).
        self.assertEqual("/usr/local/sbin/omb-netfault", H)

    def test_runner_prefix_for_ssh_and_for_a_container(self):
        ssh = loadtest.FaultRunner.for_args(vm="omb-vm", fault_cmd=None)
        self.assertEqual(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15",
                          "omb-vm", "sudo"], ssh.prefix)
        docker = loadtest.FaultRunner.for_args(vm=None, fault_cmd="docker exec omb-vm")
        self.assertEqual(["docker", "exec", "omb-vm"], docker.prefix)
        self.assertIsNone(loadtest.FaultRunner.for_args(vm=None, fault_cmd=None))


class BridgeHostCheckTest(unittest.TestCase):
    """T-277: the check of the bridge host before the run needs the fault helper only for network faults."""

    class Runner(FakeRunner):
        def __init__(self, ok=True, clock=None):
            super().__init__()
            self.ok, self.clock = ok, clock

        def run(self, *args, **kwargs):
            self.calls.append(list(args))
            return self.ok

        def output(self, *args, **kwargs):
            return "%.3f" % (self.clock if self.clock is not None else loadtest.time.time())

    def test_network_faults_need_the_helper(self):
        runner = self.Runner()
        self.assertIsNone(loadtest.bridge_host_problem(runner, [(60, "cut", "link-all", 30, {})]))
        self.assertEqual([H, "clear", "all"], runner.calls[0])

    def test_without_network_faults_only_the_connection_is_checked(self):
        runner = self.Runner()
        self.assertIsNone(loadtest.bridge_host_problem(runner, [(60, "kill", "omb-postgres", 30, {})]))
        self.assertEqual([["true"]], runner.calls)

    def test_a_failed_connection_or_helper_stops_the_run(self):
        self.assertIn("helper", loadtest.bridge_host_problem(self.Runner(ok=False), [(60, "cut", "link-all", 30, {})]))
        problem = loadtest.bridge_host_problem(self.Runner(ok=False), [])
        self.assertIn("cannot connect", problem)
        self.assertNotIn("helper", problem)

    def test_a_wrong_clock_stops_the_run(self):
        runner = self.Runner(clock=loadtest.time.time() - 600)
        self.assertIn("clock", loadtest.bridge_host_problem(runner, []))


class PartialRunTest(unittest.TestCase):
    """T-237: a run that stops early still gives a summary from the files that it wrote."""

    def setUp(self):
        self.out = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.out)

    def write(self, name, header, rows):
        with open(os.path.join(self.out, name), "w", newline="") as f:
            w = csv.writer(f)
            w.writerow(header)
            w.writerows(rows)

    def test_summary_from_files(self):
        self.write("sent.csv", ["pair", "seq", "sent_ns", "size", "file"],
                   [["DPCU1", 1, 10 * S, 200, "a"], ["DPCU1", 2, 11 * S, 200, "b"], ["DPCU2", 1, 12 * S, 200, "c"]])
        self.write("received.csv", ["pair", "seq", "arrived_ns", "detected_ns", "intact", "file"],
                   [["DPCU1", 1, 13 * S, 0, 1, "a"], ["DPCU2", 1, 14 * S, 0, 1, "c"], ["DPCU2", 1, 15 * S, 0, 1, "c"]])
        with open(os.path.join(self.out, "settings.json"), "w") as f:
            json.dump({"run_id": "r1"}, f)
        summary = checker.summary_from_files(self.out, in_flight_s=0)
        self.assertTrue(summary["partial"])
        self.assertEqual("r1", summary["run_id"])
        self.assertEqual([2], summary["pairs"]["DPCU1"]["lost"])
        self.assertEqual([1], summary["pairs"]["DPCU2"]["duplicates"])
        self.assertFalse(summary["passed"])
        self.assertAlmostEqual(3000.0, summary["pairs"]["DPCU1"]["latency_ms"][50])

    def test_messages_sent_just_before_the_stop_are_not_lost(self):
        # The run stopped before these messages arrived: they are "in flight", not lost.
        self.write("sent.csv", ["pair", "seq", "sent_ns", "size", "file"],
                   [["DPCU1", 1, 10 * S, 200, "a"], ["DPCU1", 2, 100 * S, 200, "b"]])
        self.write("received.csv", ["pair", "seq", "arrived_ns", "detected_ns", "intact", "file"],
                   [["DPCU1", 1, 12 * S, 0, 1, "a"]])
        with open(os.path.join(self.out, "settings.json"), "w") as f:
            json.dump({"run_id": "r1"}, f)
        summary = checker.summary_from_files(self.out, in_flight_s=300)
        self.assertEqual([], summary["pairs"]["DPCU1"]["lost"])
        self.assertEqual([2], summary["pairs"]["DPCU1"]["in_flight"])
        self.assertTrue(summary["passed"])


class RecoveryTest(unittest.TestCase):
    """T-238: recovery time after each fault, for the pairs that the fault hits."""

    def test_affected_pairs(self):
        self.assertEqual(["DPCU1"], checker.affected_pairs("link-ibmmq"))
        self.assertEqual(["DPCU2"], checker.affected_pairs("rabbitmq"))
        self.assertEqual(["DPCU3"], checker.affected_pairs("link-servicebus"))
        for target in ("link-samba", "samba", "link-all", "omb", "postgres"):
            self.assertEqual(["DPCU1", "DPCU2", "DPCU3"], checker.affected_pairs(target))

    def test_recovery_is_the_time_until_all_messages_sent_up_to_the_end_arrived(self):
        fault = {"start_ns": 100 * S, "end_ns": 200 * S, "target": "link-rabbitmq", "action": "cut"}
        sent = {"DPCU2": {1: 50 * S, 2: 150 * S, 3: 190 * S, 4: 250 * S}}
        arrivals = {"DPCU2": {1: 51 * S, 2: 230 * S, 3: 245 * S, 4: 251 * S}}
        r = checker.fault_recovery(fault, sent, arrivals)["DPCU2"]
        self.assertEqual(2, r["sent_during"])
        self.assertAlmostEqual(45.0, r["recovery_s"])
        self.assertAlmostEqual(80.0, r["max_latency_s"])
        self.assertTrue(r["complete"])

    def test_no_wait_when_nothing_was_held(self):
        fault = {"start_ns": 100 * S, "end_ns": 200 * S, "target": "link-ibmmq", "action": "delay"}
        r = checker.fault_recovery(fault, {"DPCU1": {1: 150 * S}}, {"DPCU1": {1: 151 * S}})["DPCU1"]
        self.assertEqual(0.0, r["recovery_s"])

    def test_a_missing_message_makes_the_recovery_incomplete(self):
        fault = {"start_ns": 100 * S, "end_ns": 200 * S, "target": "link-ibmmq", "action": "cut"}
        r = checker.fault_recovery(fault, {"DPCU1": {1: 150 * S, 2: 160 * S}}, {"DPCU1": {1: 210 * S}})["DPCU1"]
        self.assertFalse(r["complete"])
        self.assertAlmostEqual(10.0, r["recovery_s"])

    def test_summary_per_pair_and_fault_kind(self):
        rows = [{"pair": "DPCU1", "action": "cut", "recovery_s": 10.0},
                {"pair": "DPCU1", "action": "cut", "recovery_s": 30.0},
                {"pair": "DPCU1", "action": "cut", "recovery_s": 20.0},
                {"pair": "DPCU2", "action": "delay", "recovery_s": 0.0}]
        s = checker.recovery_summary(rows)
        self.assertEqual({"count": 3, "median_s": 20.0, "max_s": 30.0}, s[("DPCU1", "cut")])
        self.assertEqual({"count": 1, "median_s": 0.0, "max_s": 0.0}, s[("DPCU2", "delay")])


class LogSummaryTest(unittest.TestCase):
    """T-238 (part 2): the warnings and errors of the bridge log are counted by level, route and exception."""

    def test_groups(self):
        lines = [
            "2026-12-19T13:00:00+0000 vm omb[1]: 2026-12-19T13:00:00.000Z  WARN 1 --- [omb] [t1] "
            "o.a.c.p.e.DefaultErrorHandler : Failed delivery on route DPCU2-smb-to-rabbit. caught: "
            "java.net.ConnectException: Connection refused",
            "2026-12-19T13:00:01+0000 vm omb[1]: 2026-12-19T13:00:01.000Z  WARN 1 --- [omb] [t1] "
            "o.a.c.p.e.DefaultErrorHandler : Failed delivery on route DPCU2-smb-to-rabbit. caught: "
            "java.net.ConnectException: Connection refused",
            "2026-12-19T13:00:02+0000 vm omb[1]: 2026-12-19T13:00:02.000Z ERROR 1 --- [omb] [t2] "
            "c.r.c.i.ForgivingExceptionHandler : An unexpected connection driver error occurred",
            "2026-12-19T13:00:03+0000 vm omb[1]: 2026-12-19T13:00:03.000Z  INFO 1 --- [omb] [t3] a.b.C : all good",
        ]
        groups = checker.log_problems(lines)
        self.assertEqual([(("WARN", "DPCU2-smb-to-rabbit", "java.net.ConnectException"), 2),
                          (("ERROR", "-", "c.r.c.i.ForgivingExceptionHandler"), 1)], groups)


if __name__ == "__main__":
    unittest.main()
