"""Test messages, traffic plan and result analysis of the load and failure test.

Pure functions without I/O, so they can be unit tested (dev/loadtest/tests/test_checker.py).

A test message is a text file. The first line names the run, the pair, the sequence number, the
send time and a SHA-256 checksum of the body:

    OMB-LOADTEST run=<run> pair=<pair> seq=<n> sent_ns=<t> size=<bytes> sha256=<hex>

The bridge may change the file name on the way, so the checker identifies messages by this line.
"""
import hashlib
import math
import string
from dataclasses import dataclass, field

MAGIC = b"OMB-LOADTEST "
_BODY_CHARS = (string.ascii_letters + string.digits + " .,;-_").encode("ascii")


@dataclass(frozen=True)
class Header:
    run: str
    pair: str
    seq: int
    sent_ns: int
    size: int
    intact: bool


@dataclass(frozen=True)
class Received:
    pair: str
    seq: int
    arrived_ns: int
    intact: bool
    file: str


@dataclass
class PairResult:
    sent: int = 0
    delivered: int = 0
    lost: list = field(default_factory=list)
    duplicates: list = field(default_factory=list)
    out_of_order: int = 0
    out_of_order_seqs: list = field(default_factory=list)
    damaged: int = 0
    unexpected: list = field(default_factory=list)
    latencies_ns: list = field(default_factory=list)


def make_payload(run, pair, seq, size, rng, sent_ns=0):
    """A test message with a body of `size` printable ASCII bytes in lines of 100 characters."""
    body = bytearray(rng.choice(_BODY_CHARS) for _ in range(size))
    for i in range(99, size, 100):
        body[i] = 10
    body = bytes(body)
    digest = hashlib.sha256(body).hexdigest()
    header = "OMB-LOADTEST run=%s pair=%s seq=%d sent_ns=%d size=%d sha256=%s\n" % (
        run, pair, seq, sent_ns, size, digest)
    return header.encode("ascii") + body


def parse_payload(data):
    """The header of a test message, or None if the data is not a test message."""
    if not data.startswith(MAGIC):
        return None
    end = data.find(b"\n")
    if end < 0:
        return None
    try:
        fields = dict(item.split("=", 1) for item in data[len(MAGIC):end].decode("ascii").split())
        body = data[end + 1:]
        size = int(fields["size"])
        intact = len(body) == size and hashlib.sha256(body).hexdigest() == fields["sha256"]
        return Header(fields["run"], fields["pair"], int(fields["seq"]), int(fields["sent_ns"]), size, intact)
    except (KeyError, ValueError, UnicodeDecodeError):
        return None


def analyse(sent, received):
    """Compares what was sent with what arrived.

    sent:     {pair: {seq: sent_ns}}
    received: list of Received, in any order; arrival order is by arrived_ns.

    A copy of a message that arrived before is a duplicate. A message that arrives after a message
    with a higher sequence number (of the same pair) is out of order. A damaged copy does not count
    as delivered.
    """
    results = {pair: PairResult(sent=len(seqs)) for pair, seqs in sent.items()}
    by_pair = {}
    for item in received:
        by_pair.setdefault(item.pair, []).append(item)
    for pair, items in by_pair.items():
        result = results.setdefault(pair, PairResult())
        expected = sent.get(pair, {})
        seen = set()
        highest = None
        for item in sorted(items, key=lambda r: r.arrived_ns):
            if item.seq not in expected:
                result.unexpected.append(item.seq)
                continue
            if not item.intact:
                result.damaged += 1
                continue
            if item.seq in seen:
                result.duplicates.append(item.seq)
                continue
            if highest is not None and item.seq < highest:
                result.out_of_order += 1
                result.out_of_order_seqs.append(item.seq)
            seen.add(item.seq)
            highest = item.seq if highest is None else max(highest, item.seq)
            result.latencies_ns.append(item.arrived_ns - expected[item.seq])
        result.delivered = len(seen)
        result.lost = sorted(set(expected) - seen)
    for pair, result in results.items():
        if pair not in by_pair:
            result.lost = sorted(sent.get(pair, {}))
    return results


def percentile(values, p):
    """Nearest-rank percentile; None for an empty list."""
    if not values:
        return None
    ordered = sorted(values)
    rank = max(1, math.ceil(p / 100 * len(ordered)))
    return ordered[rank - 1]


def traffic_plan(duration_s, rate_per_s, burst_every_s, burst_size, rng, extra_bursts=()):
    """Send times in seconds from the start: a Poisson stream at rate_per_s plus bursts.

    A burst puts burst_size messages at the same moment, every burst_every_s seconds (not at the
    start). burst_every_s 0 means no bursts. extra_bursts are more bursts as (time, size), for
    example from a failure plan.
    """
    times = []
    t = 0.0
    if rate_per_s > 0:
        while True:
            t += rng.expovariate(rate_per_s)
            if t >= duration_s:
                break
            times.append(t)
    if burst_every_s > 0 and burst_size > 0:
        at = float(burst_every_s)
        while at < duration_s:
            times.extend([at] * burst_size)
            at += burst_every_s
    for at, size in extra_bursts:
        if 0 <= at < duration_s:
            times.extend([float(at)] * size)
    return sorted(times)


def message_size(rng):
    """Body size in bytes: mostly small messages, some medium, a few large (up to 200 KB)."""
    roll = rng.random()
    if roll < 0.80:
        return rng.randint(200, 4_000)
    if roll < 0.97:
        return rng.randint(4_000, 50_000)
    return rng.randint(50_000, 200_000)


PAIRS = ["DPCU1", "DPCU2", "DPCU3"]
# The pair that a link or a container serves. Samba, the bridge and its database serve all pairs.
PAIR_OF_TARGET = {"ibmmq": "DPCU1", "rabbitmq": "DPCU2", "servicebus": "DPCU3"}


def affected_pairs(target):
    """The pairs that a fault on a link (link-<name>) or a container hits."""
    pair = PAIR_OF_TARGET.get(target[5:] if target.startswith("link-") else target)
    return [pair] if pair else list(PAIRS)


def summarise(sent, received, run_id=None, in_flight_ns=None):
    """The summary of a run: loss, duplicates, order, damage and latency per pair.

    sent: {pair: {seq: sent_ns}}, received: list of Received. With in_flight_ns, a missing message
    sent at or after this time is "in flight", not lost (the run stopped before it could arrive).
    """
    results = analyse(sent, received)
    summary = {"run_id": run_id, "pairs": {}}
    for pair, r in results.items():
        lost = r.lost
        in_flight = []
        if in_flight_ns is not None:
            in_flight = [seq for seq in lost if sent.get(pair, {}).get(seq, 0) >= in_flight_ns]
            lost = [seq for seq in lost if seq not in set(in_flight)]
        lat = r.latencies_ns
        summary["pairs"][pair] = {
            "sent": r.sent, "delivered": r.delivered, "lost": lost, "in_flight": in_flight,
            "duplicates": r.duplicates, "out_of_order": r.out_of_order,
            "out_of_order_seqs": r.out_of_order_seqs[:50], "damaged": r.damaged, "unexpected": r.unexpected,
            "latency_ms": {p: (percentile(lat, p) / 1e6 if lat else None) for p in (50, 95, 99, 100)}}
    summary["passed"] = all(not p["lost"] and not p["duplicates"] and not p["out_of_order"] and not p["damaged"]
                            for p in summary["pairs"].values())
    return summary


def read_results(out):
    """Sent times {pair: {seq: sent_ns}} and the list of Received from sent.csv and received.csv."""
    import csv
    import os
    sent, received = {}, []
    path = os.path.join(out, "sent.csv")
    if os.path.exists(path):
        with open(path, newline="") as f:
            for row in csv.DictReader(f):
                sent.setdefault(row["pair"], {})[int(row["seq"])] = int(row["sent_ns"])
    path = os.path.join(out, "received.csv")
    if os.path.exists(path):
        with open(path, newline="") as f:
            for row in csv.DictReader(f):
                received.append(Received(row["pair"], int(row["seq"]), int(row["arrived_ns"]),
                                         row["intact"] == "1", row["file"]))
    return sent, received


def summary_from_files(out, in_flight_s=300):
    """The summary of a run that stopped early, made from its files. It has "partial": true.

    The messages sent in the last in_flight_s seconds before the last arrival and not arrived are in
    flight, not lost.
    """
    import json
    import os
    sent, received = read_results(out)
    settings = {}
    if os.path.exists(os.path.join(out, "settings.json")):
        with open(os.path.join(out, "settings.json")) as f:
            settings = json.load(f)
    last = max([r.arrived_ns for r in received] + [0])
    summary = summarise(sent, received, settings.get("run_id"), in_flight_ns=last - int(in_flight_s * 1e9))
    summary["partial"] = True
    return summary


def first_arrivals(received):
    """{pair: {seq: first arrival time}} of the intact copies."""
    arrivals = {}
    for r in received:
        if r.intact:
            seqs = arrivals.setdefault(r.pair, {})
            if r.seq not in seqs or r.arrived_ns < seqs[r.seq]:
                seqs[r.seq] = r.arrived_ns
    return arrivals


def fault_recovery(fault, sent, arrivals, lead_s=300):
    """The effect of one fault on each pair that it hits.

    fault: {"start_ns", "end_ns", "target", "action"}. The messages of a pair sent from lead_s seconds
    before the start up to the end must arrive. recovery_s is the time from the end of the fault until
    the last of them arrived (0 if all arrived before the end). complete is false if one is missing.
    """
    start, end = int(fault["start_ns"]), int(fault["end_ns"])
    out = {}
    for pair in affected_pairs(fault["target"]):
        seqs = [seq for seq, t in sent.get(pair, {}).items() if start - lead_s * 1e9 <= t <= end]
        got = arrivals.get(pair, {})
        times = [got[seq] for seq in seqs if seq in got]
        during = [seq for seq in seqs if sent[pair][seq] >= start]
        latencies = [(got[seq] - sent[pair][seq]) / 1e9 for seq in during if seq in got]
        out[pair] = {"sent_during": len(during),
                     "recovery_s": max(0.0, (max(times) - end) / 1e9) if times else 0.0,
                     "max_latency_s": max(latencies) if latencies else None,
                     "complete": len(times) == len(seqs)}
    return out


def recovery_summary(rows):
    """Median and maximum recovery time for each (pair, fault action)."""
    groups = {}
    for row in rows:
        groups.setdefault((row["pair"], row["action"]), []).append(row["recovery_s"])
    result = {}
    for key, values in sorted(groups.items()):
        ordered = sorted(values)
        mid = len(ordered) // 2
        median = ordered[mid] if len(ordered) % 2 else (ordered[mid - 1] + ordered[mid]) / 2
        result[key] = {"count": len(values), "median_s": median, "max_s": ordered[-1]}
    return result


ROUTE_IDS = ["DPCU1-smb-to-ibm", "DPCU1-ibm-to-smb", "DPCU2-smb-to-rabbit", "DPCU2-rabbit-to-smb",
             "DPCU3-smb-to-asb", "DPCU3-asb-to-smb"]


def log_problems(lines, top=20):
    """The WARN and ERROR lines of the bridge log, counted by (level, route, exception or logger).

    The route is "-" when the line names no route of the loopback setup. Without an exception
    class, the logger name stands in its place. The result is sorted by count, highest first.
    """
    import re
    level_re = re.compile(r"\s(WARN|ERROR)\s")
    exception_re = re.compile(r"\b((?:[a-z]\w*\.)+[A-Z]\w*(?:Exception|Error))\b")
    logger_re = re.compile(r"\s(\S+)\s+:\s")
    counts = {}
    order = []
    for line in lines:
        level = level_re.search(line)
        if not level:
            continue
        route = next((r for r in ROUTE_IDS if r in line), "-")
        exception = exception_re.search(line)
        if exception:
            what = exception.group(1)
        else:
            logger = logger_re.search(line)
            what = logger.group(1) if logger else "?"
        key = (level.group(1), route, what)
        if key not in counts:
            order.append(key)
        counts[key] = counts.get(key, 0) + 1
    ranked = sorted(order, key=lambda k: (-counts[k], order.index(k)))
    return [(k, counts[k]) for k in ranked[:top]]


def memory_series(samples, name, t0):
    """Memory of one container in MiB, by minute since t0.

    A stopped container shows 0 bytes in docker stats. The series has NaN there, and also when the
    container is missing, so the chart shows a gap. Samples without container stats are left out.
    """
    xs, ys = [], []
    for sample in samples:
        containers = sample.get("containers")
        if not containers:
            continue
        mem = (containers.get(name) or {}).get("mem")
        xs.append((sample["t_ns"] - t0) / 60e9)
        ys.append(mem / 2 ** 20 if mem else float("nan"))
    return xs, ys
