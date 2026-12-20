"""Unit tests of the fault timetable generator dev/loadtest/faultplan.py (T-235).

Run with: python3 -m unittest discover -s dev/loadtest/tests
"""
import contextlib
import io
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import faultplan  # noqa: E402

H, M = 3600, 60
NETWORK = {"delay", "loss", "rate", "flap", "cut", "reject"}
LINKS = {"link-ibmmq", "link-rabbitmq", "link-servicebus", "link-samba", "link-all"}


class FaultPlanTest(unittest.TestCase):
    """T-235: the timetable of a long run is random, repeatable and keeps its rules."""

    def plan(self, seed=7, **kwargs):
        return faultplan.generate(12 * H, seed, **kwargs)

    def test_same_seed_gives_the_same_plan_and_another_seed_a_different_plan(self):
        self.assertEqual(faultplan.format_plan(self.plan(7)), faultplan.format_plan(self.plan(7)))
        self.assertNotEqual(faultplan.format_plan(self.plan(7)), faultplan.format_plan(self.plan(8)))

    def test_twelve_hours_have_the_planned_mix_of_30_faults(self):
        for seed in range(1, 21):
            faults = self.plan(seed).faults
            counts = {}
            for f in faults:
                kind = "broker" if f.target in faultplan.BROKERS else f.action if f.target != "omb" else "omb"
                counts[kind] = counts.get(kind, 0) + 1
            self.assertEqual({"delay": 6, "loss": 5, "rate": 3, "flap": 4, "cut": 6, "reject": 2, "broker": 3,
                              "omb": 1}, counts, seed)

    def test_baseline_and_last_hour_have_no_fault(self):
        for seed in range(1, 21):
            faults = self.plan(seed).faults
            self.assertGreaterEqual(faults[0].at, 30 * M, seed)
            self.assertLessEqual(max(f.at + f.length for f in faults), 11 * H, seed)

    def test_at_least_ten_minutes_of_healthy_network_between_two_faults(self):
        for seed in range(1, 21):
            faults = self.plan(seed).faults
            for before, after in zip(faults, faults[1:]):
                self.assertGreaterEqual(after.at - (before.at + before.length), 10 * M, (seed, before, after))

    def test_lengths_and_values_stay_in_their_ranges(self):
        for seed in range(1, 21):
            for f in self.plan(seed).faults:
                if f.action in NETWORK:
                    self.assertIn(f.target, LINKS)
                lo, hi = {"delay": (2, 20), "loss": (2, 15), "rate": (5, 20), "flap": (3, 10), "cut": (1, 15),
                          "reject": (1, 5)}.get(f.action, (0, 2))
                if f.action in NETWORK:
                    self.assertTrue(lo * M <= f.length <= hi * M, f)
                if f.action == "delay":
                    delay = int(f.values["delay"].rstrip("ms"))
                    jitter = int(f.values["jitter"].rstrip("ms"))
                    self.assertTrue(50 <= delay <= 500 and 0.1 * delay - 1 <= jitter <= 0.3 * delay + 1, f)
                elif f.action == "loss":
                    self.assertTrue(1 <= float(f.values["loss"].rstrip("%")) <= 10, f)
                elif f.action == "rate":
                    self.assertIn(f.values["rate"], ("256kbit", "512kbit", "1mbit", "2mbit"))
                elif f.action == "flap":
                    self.assertTrue(5 <= int(f.values["down"].rstrip("s")) <= 30, f)
                    self.assertTrue(10 <= int(f.values["up"].rstrip("s")) <= 60, f)
                elif f.action == "kill":
                    self.assertIn(f.target, faultplan.BROKERS)
                    self.assertTrue(30 <= f.length <= 120, f)
                elif f.action == "restart":
                    self.assertIn(f.target, faultplan.BROKERS | {"omb"})

    def test_about_one_network_fault_in_five_hits_all_links(self):
        network = [f for seed in range(1, 41) for f in self.plan(seed).faults if f.action in NETWORK]
        share = sum(1 for f in network if f.target == "link-all") / len(network)
        self.assertTrue(0.12 < share < 0.28, share)
        self.assertEqual(LINKS, {f.target for f in network})

    def test_bursts_are_random_and_two_or_three_fall_into_a_fault(self):
        for seed in range(1, 21):
            plan = self.plan(seed)
            self.assertTrue(8 <= len(plan.bursts) <= 12, seed)
            self.assertTrue(all(100 <= b.size <= 500 for b in plan.bursts), seed)
            self.assertTrue(all(30 * M <= b.at <= 11 * H for b in plan.bursts), seed)
            inside = [b for b in plan.bursts
                      if any(f.action in NETWORK and f.at < b.at < f.at + f.length for f in plan.faults)]
            self.assertTrue(2 <= len(inside), (seed, inside))

    def test_text_has_one_line_per_step_in_time_order(self):
        text = faultplan.format_plan(self.plan(3))
        lines = [l for l in text.splitlines() if l and not l.startswith("#")]
        self.assertEqual(len(self.plan(3).faults) + len(self.plan(3).bursts), len(lines))
        times = [int(l.split()[0].rstrip("s")) for l in lines]
        self.assertEqual(sorted(times), times)
        self.assertTrue(any(re.fullmatch(r"\d+s +delay +link-\w+ +\d+s +delay=\d+ms jitter=\d+ms", l) for l in lines))
        self.assertTrue(any(re.fullmatch(r"\d+s +burst +all +\d+", l) for l in lines))
        self.assertIn("seed 3", text)

    def test_too_many_faults_for_the_length_are_refused(self):
        with self.assertRaises(ValueError):
            faultplan.generate(2 * H, 1)

    def test_a_short_run_takes_its_own_mix(self):
        plan = faultplan.generate(60 * M, 1, mix={"cut": 2, "flap": 1, "broker": 1}, baseline=5 * M,
                                  quiet_end=10 * M, min_gap=3 * M, bursts=(2, 2))
        self.assertEqual(4, len(plan.faults))
        self.assertEqual(2, len(plan.bursts))
        self.assertGreaterEqual(plan.faults[0].at, 5 * M)

    def test_the_check_run_of_the_guide_fits_with_a_maximum_length(self):
        """T-248: the 20-minute check run of docs/testing/network-fault-test.md."""
        args = ["--duration", "20m", "--seed", "1", "--mix", "delay=1,cut=1,flap=1", "--baseline", "3m",
                "--quiet-end", "5m", "--min-gap", "2m", "--bursts", "1", "--max-length", "2m"]
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            faultplan.main(args)
        lines = [l for l in out.getvalue().splitlines() if l and not l.startswith("#")]
        faults = [l for l in lines if " burst " not in l]
        self.assertEqual(3, len(faults))
        for line in faults:
            self.assertLessEqual(int(line.split()[3].rstrip("s")), 120, line)

    def test_maximum_length_caps_each_fault(self):
        plan = faultplan.generate(12 * H, 2, max_length=5 * M)
        self.assertTrue(all(f.length <= 5 * M for f in plan.faults if f.action != "restart"))


if __name__ == "__main__":
    unittest.main()
