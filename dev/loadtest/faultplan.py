#!/usr/bin/env python3
"""Makes a random timetable of network faults, broker restarts and bursts for a long run.

The output is a failure plan for dev/loadtest/loadtest.py (see docs/testing/network-fault-test.md).
The same seed gives the same timetable.

Usage: python3 dev/loadtest/faultplan.py --duration 12h --seed 7 > plan.txt
"""
import argparse
import random
import sys
from dataclasses import dataclass, field

H, M = 3600, 60
LINKS = ["link-ibmmq", "link-rabbitmq", "link-servicebus", "link-samba"]
BROKERS = {"rabbitmq", "ibmmq", "servicebus", "samba"}
# The mix of a 12-hour run: number of faults of each kind.
DEFAULT_MIX = {"delay": 6, "loss": 5, "rate": 3, "flap": 4, "cut": 6, "reject": 2, "broker": 3, "omb": 1}
# The length range of each kind of fault, in seconds.
LENGTHS = {"delay": (2 * M, 20 * M), "loss": (2 * M, 15 * M), "rate": (5 * M, 20 * M), "flap": (3 * M, 10 * M),
           "cut": (1 * M, 15 * M), "reject": (1 * M, 5 * M)}
RATES = ["256kbit", "512kbit", "1mbit", "2mbit"]
ALL_LINKS_SHARE = 0.2


@dataclass
class Fault:
    at: int
    action: str
    target: str
    length: int
    values: dict = field(default_factory=dict)


@dataclass
class Burst:
    at: int
    size: int


@dataclass
class Plan:
    seed: int
    duration: int
    faults: list
    bursts: list


def make_fault(kind, rng, max_length=None):
    """One fault without its start time. max_length caps the length of a network fault."""
    if kind == "broker":
        target = rng.choice(sorted(BROKERS))
        if rng.random() < 0.5:
            return Fault(0, "kill", target, rng.randint(30, 120))
        return Fault(0, "restart", target, 60)
    if kind == "omb":
        return Fault(0, "restart", "omb", 120)
    if kind not in LENGTHS:
        raise ValueError("unknown fault kind: %s" % kind)
    lo, hi = LENGTHS[kind]
    length = rng.randint(lo // 10, hi // 10) * 10
    if max_length:
        length = min(length, max_length)
    target = "link-all" if rng.random() < ALL_LINKS_SHARE else rng.choice(LINKS)
    values = {}
    if kind == "delay":
        delay = rng.randint(5, 50) * 10
        values = {"delay": "%dms" % delay, "jitter": "%dms" % round(delay * rng.uniform(0.1, 0.3))}
    elif kind == "loss":
        values = {"loss": "%d%%" % rng.randint(1, 10)}
    elif kind == "rate":
        values = {"rate": rng.choice(RATES)}
    elif kind == "flap":
        values = {"down": "%ds" % rng.randint(5, 30), "up": "%ds" % rng.randint(10, 60)}
    return Fault(0, kind, target, length, values)


def generate(duration, seed, mix=None, baseline=30 * M, quiet_end=60 * M, min_gap=10 * M, bursts=(8, 12),
             max_length=None):
    """A timetable for a run of 'duration' seconds.

    No fault starts in the baseline at the start, and no fault is active in the quiet time at the end.
    Between two faults the network is healthy for at least min_gap seconds.
    """
    rng = random.Random(seed)
    mix = dict(DEFAULT_MIX if mix is None else mix)
    window = duration - baseline - quiet_end
    kinds = [k for k, n in sorted(mix.items()) for _ in range(n)]
    for _attempt in range(200):
        faults = [make_fault(k, rng, max_length) for k in kinds]
        rng.shuffle(faults)
        need = sum(f.length for f in faults) + min_gap * max(0, len(faults) - 1)
        if need <= window:
            break
    else:
        raise ValueError("%d faults do not fit into %d minutes (with %d minutes between faults)"
                         % (len(kinds), window // M, min_gap // M))
    # Share the free time at random between the gaps (before the first fault, between, after the last).
    weights = [rng.random() for _ in range(len(faults) + 1)]
    slack = window - need
    t = baseline + int(slack * weights[0] / sum(weights))
    for i, f in enumerate(faults):
        f.at = t
        t += f.length + min_gap + int(slack * weights[i + 1] / sum(weights))
    plan_bursts = []
    count = rng.randint(*bursts)
    hits = [f for f in faults if f.action in ("cut", "flap", "rate") and f.length >= 2 * M]
    for f in rng.sample(hits, min(len(hits), rng.randint(2, 3), count)):
        plan_bursts.append(Burst(f.at + min(60, f.length // 3), rng.randint(100, 500)))
    while len(plan_bursts) < count:
        plan_bursts.append(Burst(rng.randint(baseline, duration - quiet_end), rng.randint(100, 500)))
    plan_bursts.sort(key=lambda b: b.at)
    return Plan(seed, duration, faults, plan_bursts)


def format_plan(plan):
    """The timetable as a failure plan of loadtest.py."""
    lines = ["# Network fault plan: %d faults and %d bursts in %.1f hours, seed %d (dev/loadtest/faultplan.py)."
             % (len(plan.faults), len(plan.bursts), plan.duration / H, plan.seed),
             "# Format: <at> <action> <target> [<length>] [<name>=<value> ...], and <at> burst all <messages per pair>."]
    steps = [(f.at, 0, f) for f in plan.faults] + [(b.at, 1, b) for b in plan.bursts]
    for at, _, step in sorted(steps, key=lambda s: (s[0], s[1])):
        if isinstance(step, Burst):
            lines.append("%-7s burst    all              %d" % ("%ds" % at, step.size))
            continue
        length = "" if step.action == "restart" else "%ds" % step.length
        values = " ".join("%s=%s" % kv for kv in step.values.items())
        lines.append(("%-7s %-8s %-16s %-6s %s" % ("%ds" % at, step.action, step.target, length, values)).rstrip())
    return "\n".join(lines) + "\n"


def main(argv=None):
    sys.path.insert(0, __file__.rsplit("/", 1)[0])
    from loadtest import parse_duration
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--duration", type=parse_duration, default=parse_duration("12h"))
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--mix", help="kinds and numbers, for example cut=2,flap=1,broker=1 (default: the 12-hour mix)")
    parser.add_argument("--baseline", type=parse_duration, default=parse_duration("30m"))
    parser.add_argument("--quiet-end", type=parse_duration, default=parse_duration("60m"))
    parser.add_argument("--min-gap", type=parse_duration, default=parse_duration("10m"))
    parser.add_argument("--bursts", default="8-12", help="number of bursts, for example 8-12 or 2")
    parser.add_argument("--max-length", type=parse_duration, default=None,
                        help="maximum length of a network fault, for example 2m for a short check run")
    args = parser.parse_args(argv)
    mix = None
    if args.mix:
        mix = {k: int(v) for k, v in (item.split("=") for item in args.mix.split(","))}
    lo, _, hi = args.bursts.partition("-")
    try:
        plan = generate(int(args.duration), args.seed, mix, int(args.baseline), int(args.quiet_end),
                        int(args.min_gap), (int(lo), int(hi or lo)),
                        int(args.max_length) if args.max_length else None)
    except ValueError as e:
        sys.exit("faultplan: %s" % e)
    sys.stdout.write(format_plan(plan))


if __name__ == "__main__":
    main()
