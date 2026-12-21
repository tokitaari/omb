"""Unit tests of the load-test checker (T-208 to T-211, see docs/testing/test-catalog.md).

Run with: python3 -m unittest discover -s dev/loadtest/tests
"""
import math
import os
import random
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import checker  # noqa: E402


class PayloadTest(unittest.TestCase):
    """T-208: a test message carries run, pair, sequence number and a checksum of its body."""

    def test_round_trip(self):
        data = checker.make_payload("r1", "DPCU2", 42, 1_000, random.Random(1), sent_ns=123)
        header = checker.parse_payload(data)
        self.assertEqual(("r1", "DPCU2", 42, 123), (header.run, header.pair, header.seq, header.sent_ns))
        self.assertTrue(header.intact)
        self.assertEqual(1_000, header.size)

    def test_changed_body_is_not_intact(self):
        data = bytearray(checker.make_payload("r1", "DPCU1", 1, 200, random.Random(2)))
        data[-1] = ord("#") if data[-1] != ord("#") else ord("+")
        self.assertFalse(checker.parse_payload(bytes(data)).intact)

    def test_cut_body_is_not_intact(self):
        data = checker.make_payload("r1", "DPCU1", 1, 200, random.Random(3))
        self.assertFalse(checker.parse_payload(data[:-10]).intact)

    def test_other_file_is_not_a_test_message(self):
        self.assertIsNone(checker.parse_payload(b"loopback-DPCU1-123\n"))

    def test_body_is_printable_ascii(self):
        data = checker.make_payload("r1", "DPCU3", 7, 5_000, random.Random(4))
        self.assertTrue(all(32 <= b < 127 or b == 10 for b in data))


class AnalyseTest(unittest.TestCase):
    """T-209: loss, duplicates, order and damage are found per pair."""

    @staticmethod
    def received(seq, at, intact=True):
        return checker.Received(pair="P", seq=seq, arrived_ns=at, intact=intact, file="f%d" % seq)

    def test_all_delivered_in_order(self):
        sent = {"P": {1: 0, 2: 10, 3: 20}}
        result = checker.analyse(sent, [self.received(1, 5), self.received(2, 15), self.received(3, 25)])["P"]
        self.assertEqual((3, 3, [], [], 0, 0), (result.sent, result.delivered, result.lost, result.duplicates,
                                                result.out_of_order, result.damaged))
        self.assertEqual([5, 5, 5], result.latencies_ns)

    def test_lost_message(self):
        result = checker.analyse({"P": {1: 0, 2: 1, 3: 2}}, [self.received(1, 5), self.received(3, 6)])["P"]
        self.assertEqual([2], result.lost)

    def test_duplicate_is_counted_once_per_extra_copy(self):
        result = checker.analyse({"P": {1: 0, 2: 1}},
                                 [self.received(1, 5), self.received(2, 6), self.received(2, 7), self.received(2, 8)])["P"]
        self.assertEqual([2, 2], result.duplicates)
        self.assertEqual(2, result.delivered)
        self.assertEqual(0, result.out_of_order)

    def test_late_duplicate_of_old_message_is_not_an_order_error(self):
        # A redelivered copy of message 1 after message 2 is a duplicate, not a reordering.
        result = checker.analyse({"P": {1: 0, 2: 1}}, [self.received(1, 5), self.received(2, 6), self.received(1, 7)])["P"]
        self.assertEqual(([1], 0), (result.duplicates, result.out_of_order))

    def test_out_of_order(self):
        # Arrival order 1, 3, 2, 4: message 2 arrived after a higher number.
        result = checker.analyse({"P": {1: 0, 2: 1, 3: 2, 4: 3}},
                                 [self.received(1, 5), self.received(3, 6), self.received(2, 7), self.received(4, 8)])["P"]
        self.assertEqual(1, result.out_of_order)
        self.assertEqual([2], result.out_of_order_seqs)

    def test_arrival_order_is_by_time_not_by_list_order(self):
        result = checker.analyse({"P": {1: 0, 2: 1}}, [self.received(2, 9), self.received(1, 5)])["P"]
        self.assertEqual(0, result.out_of_order)

    def test_damaged_message(self):
        result = checker.analyse({"P": {1: 0}}, [self.received(1, 5, intact=False)])["P"]
        self.assertEqual((1, 0), (result.damaged, result.delivered))
        self.assertEqual([1], result.lost)

    def test_unknown_message_is_reported(self):
        result = checker.analyse({"P": {1: 0}}, [self.received(1, 5), self.received(9, 6)])["P"]
        self.assertEqual([9], result.unexpected)


class PercentileTest(unittest.TestCase):
    """T-210: latency percentiles."""

    def test_percentiles(self):
        values = list(range(1, 101))
        self.assertEqual(50, checker.percentile(values, 50))
        self.assertEqual(95, checker.percentile(values, 95))
        self.assertEqual(100, checker.percentile(values, 100))
        self.assertIsNone(checker.percentile([], 50))


class ScheduleTest(unittest.TestCase):
    """T-211: the traffic plan has the base rate, the bursts and the requested length."""

    def test_base_rate_and_bursts(self):
        plan = checker.traffic_plan(duration_s=3600, rate_per_s=0.5, burst_every_s=900, burst_size=100,
                                    rng=random.Random(5))
        self.assertEqual(sorted(plan), plan)
        self.assertTrue(all(0 <= t < 3600 for t in plan))
        # Bursts at 900, 1800 and 2700 s (none at 0 and none at the end).
        self.assertEqual(300, sum(1 for t in plan if t in (900.0, 1800.0, 2700.0)))
        base = len(plan) - 300
        self.assertTrue(1500 < base < 2100, base)

    def test_no_bursts(self):
        plan = checker.traffic_plan(duration_s=600, rate_per_s=1.0, burst_every_s=0, burst_size=50,
                                    rng=random.Random(6))
        self.assertTrue(450 < len(plan) < 750, len(plan))

    def test_message_sizes(self):
        rng = random.Random(7)
        sizes = [checker.message_size(rng) for _ in range(10_000)]
        self.assertTrue(all(200 <= s <= 200_000 for s in sizes))
        self.assertTrue(sum(1 for s in sizes if s > 50_000) > 50)



class ContainerMemoryTest(unittest.TestCase):
    """T-258: the memory chart shows a gap while a container is down, not 0 MiB."""

    def test_a_stopped_or_missing_container_gives_a_gap(self):
        samples = [
            {"t_ns": 0, "containers": {"rabbitmq": {"mem": 100 * 2 ** 20}}},
            {"t_ns": 60e9, "containers": {"rabbitmq": {"mem": 0}}},
            {"t_ns": 120e9, "containers": {"other": {"mem": 1}}},
            {"t_ns": 180e9, "containers": {"rabbitmq": {"mem": None}}},
            {"t_ns": 240e9, "containers": {"rabbitmq": {"mem": 50 * 2 ** 20}}},
        ]
        xs, ys = checker.memory_series(samples, "rabbitmq", 0)
        self.assertEqual([0, 1, 2, 3, 4], xs)
        self.assertEqual(100, ys[0])
        self.assertTrue(all(math.isnan(y) for y in ys[1:4]))
        self.assertEqual(50, ys[4])

    def test_samples_without_container_stats_are_left_out(self):
        samples = [{"t_ns": 0}, {"t_ns": 60e9, "containers": None},
                   {"t_ns": 120e9, "containers": {"rabbitmq": {"mem": 2 ** 20}}}]
        self.assertEqual(([2], [1]), checker.memory_series(samples, "rabbitmq", 0))

if __name__ == "__main__":
    unittest.main()
