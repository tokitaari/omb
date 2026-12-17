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


def traffic_plan(duration_s, rate_per_s, burst_every_s, burst_size, rng):
    """Send times in seconds from the start: a Poisson stream at rate_per_s plus bursts.

    A burst puts burst_size messages at the same moment, every burst_every_s seconds (not at the
    start). burst_every_s 0 means no bursts.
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
    return sorted(times)


def message_size(rng):
    """Body size in bytes: mostly small messages, some medium, a few large (up to 200 KB)."""
    roll = rng.random()
    if roll < 0.80:
        return rng.randint(200, 4_000)
    if roll < 0.97:
        return rng.randint(4_000, 50_000)
    return rng.randint(50_000, 200_000)
