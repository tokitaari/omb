#!/usr/bin/env python3
"""Writes report.md and graphs (PNG) for a result folder of dev/loadtest/loadtest.py.

Usage: python3 dev/loadtest/report.py <result folder>
"""
import csv
import json
import os
import sys
from collections import defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import checker  # noqa: E402

import matplotlib  # noqa: E402

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402

PAIRS = ["DPCU1", "DPCU2", "DPCU3"]
LABEL = {"DPCU1": "DPCU1 (IBM MQ)", "DPCU2": "DPCU2 (RabbitMQ)", "DPCU3": "DPCU3 (Service Bus)"}
# Categorical slots 1 to 3 of the validated reference palette (light mode), in fixed order.
COLOR = {"DPCU1": "#257de0", "DPCU2": "#f47230", "DPCU3": "#00b894"}
TEXT, TEXT2, GRID, EVENT = "#191919", "#666666", "#e6e6e6", "#9c9c9c"
EXTRA = ["#6a4ce2", "#ec4647", "#008a17", "#ee7fac", "#f2a600"]


def read_csv(path):
    if not os.path.exists(path):
        return []
    with open(path, newline="") as f:
        return list(csv.DictReader(f))


def read_samples(path):
    if not os.path.exists(path):
        return []
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


def style(ax, title, ylabel):
    ax.set_title(title, loc="left", color=TEXT, fontsize=12, fontweight="bold")
    ax.set_ylabel(ylabel, color=TEXT2)
    ax.set_xlabel("minutes from start", color=TEXT2)
    ax.grid(True, color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
    for side in ("left", "bottom"):
        ax.spines[side].set_color(GRID)
    ax.tick_params(colors=TEXT2)


# Shades of the fault bands: network faults, cuts, container and bridge restarts.
BAND = {"delay": "#f2a600", "loss": "#f2a600", "rate": "#f2a600", "flap": "#ec4647", "cut": "#ec4647",
        "reject": "#ec4647"}
FAULTS = []


def mark_events(ax, events, t0):
    """A band for each network fault and a grey line for the other failure steps, labelled at the top."""
    if FAULTS:
        for f in FAULTS:
            x0, x1 = (f["start_ns"] - t0) / 60e9, (f["end_ns"] - t0) / 60e9
            label = "%s %s" % (f["action"], f["target"].replace("link-", ""))
            if f["action"] in BAND:
                ax.axvspan(x0, x1, color=BAND[f["action"]], alpha=0.12, linewidth=0, zorder=0)
            else:
                ax.axvline(x0, color=EVENT, linewidth=1, linestyle="--", zorder=0)
            ax.text(x0, 0.98, label + " ", color=TEXT2, fontsize=6, va="top", ha="right", rotation=90,
                    transform=ax.get_xaxis_transform())
        return
    begins = [e for e in events if e["kind"] == "chaos-begin"]
    for e in begins:
        x = (int(e["t_ns"]) - t0) / 60e9
        ax.axvline(x, color=EVENT, linewidth=1, linestyle="--", zorder=0)
        ax.text(x, 0.98, e["detail"] + " ", color=TEXT2, fontsize=7, va="top", ha="right", rotation=90,
                transform=ax.get_xaxis_transform())


def save(fig, out, name):
    fig.tight_layout()
    fig.savefig(os.path.join(out, name), dpi=130)
    plt.close(fig)
    return name


def read_faults(out, events):
    """The faults of faults.csv, and a fault that began but did not end (the run stopped during it)."""
    faults = [{"start_ns": int(r["start_ns"]), "end_ns": int(r["end_ns"]), "action": r["action"],
               "target": r["target"], "length_s": float(r["length_s"] or 0), "values": r["values"],
               "ok": r["ok"] == "1"} for r in read_csv(os.path.join(out, "faults.csv"))]
    begins = [e for e in events if e["kind"] == "chaos-begin"]
    if len(begins) > len(faults) and events:
        detail = begins[-1]["detail"].split()
        faults.append({"start_ns": int(begins[-1]["t_ns"]), "end_ns": int(events[-1]["t_ns"]), "action": detail[0],
                       "target": detail[1], "length_s": 0, "values": "", "ok": None})
    return faults


def main(out):
    settings = json.load(open(os.path.join(out, "settings.json")))
    summary_path = os.path.join(out, "summary.json")
    if os.path.exists(summary_path):
        summary = json.load(open(summary_path))
    else:
        # The run stopped before its end: make the summary from the files that it wrote.
        summary = checker.summary_from_files(out)
        with open(summary_path, "w") as f:
            json.dump(summary, f, indent=2)
    events = read_csv(os.path.join(out, "events.csv"))
    FAULTS[:] = read_faults(out, events)
    sent = read_csv(os.path.join(out, "sent.csv"))
    received = read_csv(os.path.join(out, "received.csv"))
    samples = read_samples(os.path.join(out, "samples.jsonl"))
    begin = next((e for e in events if e["kind"] == "traffic-begin"), None)
    t0 = int(begin["t_ns"]) if begin else (int(events[0]["t_ns"]) if events else 0)
    graphs = []

    # Throughput: messages per minute, sent (all pairs) and delivered per pair.
    fig, ax = plt.subplots(figsize=(10, 5))
    sent_by_min = defaultdict(int)
    for row in sent:
        sent_by_min[int((int(row["sent_ns"]) - t0) // 60e9)] += 1
    last = max([0] + list(sent_by_min) + [int((int(r["arrived_ns"]) - t0) // 60e9) for r in received])
    minutes = list(range(0, last + 1))
    ax.plot(minutes, [sent_by_min.get(m, 0) for m in minutes], color=TEXT2, linewidth=1.5,
            linestyle=":", label="sent (all pairs)")
    for pair in PAIRS:
        by_min = defaultdict(int)
        seen = set()
        for row in received:
            if row["pair"] == pair and row["intact"] == "1" and row["seq"] not in seen:
                seen.add(row["seq"])
                by_min[int((int(row["arrived_ns"]) - t0) // 60e9)] += 1
        ax.plot(minutes, [by_min.get(m, 0) for m in minutes], color=COLOR[pair], linewidth=2, label=LABEL[pair])
    style(ax, "Throughput: messages per minute", "messages / minute")
    ax.set_ylim(bottom=0)
    mark_events(ax, events, t0)
    ax.legend(frameon=False, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.16), ncol=3)
    graphs.append(("Throughput", save(fig, out, "throughput.png")))

    # Latency: send to arrival, 95th percentile and maximum per minute of arrival.
    sent_ns = {(r["pair"], r["seq"]): int(r["sent_ns"]) for r in sent}
    fig, ax = plt.subplots(figsize=(10, 5))
    for pair in PAIRS:
        by_min = defaultdict(list)
        seen = set()
        for row in received:
            key = (row["pair"], row["seq"])
            if row["pair"] == pair and row["intact"] == "1" and key in sent_ns and key not in seen:
                seen.add(key)
                by_min[int((int(row["arrived_ns"]) - t0) // 60e9)].append((int(row["arrived_ns"]) - sent_ns[key]) / 1e9)
        xs = sorted(by_min)
        ax.plot(xs, [checker.percentile(by_min[m], 95) for m in xs], color=COLOR[pair], linewidth=2,
                label=LABEL[pair] + " p95")
        ax.plot(xs, [checker.percentile(by_min[m], 50) for m in xs], color=COLOR[pair], linewidth=1,
                linestyle="--", label=LABEL[pair] + " p50")
    style(ax, "Latency from send to arrival (per minute of arrival)", "seconds (log scale)")
    ax.set_yscale("log")
    mark_events(ax, events, t0)
    ax.legend(frameon=False, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.16), ncol=3)
    graphs.append(("Latency", save(fig, out, "latency.png")))

    def series(path_fn):
        xs, ys = [], []
        for s in samples:
            try:
                value = path_fn(s)
            except (KeyError, TypeError):
                value = None
            if value is not None:
                xs.append((s["t_ns"] - t0) / 60e9)
                ys.append(value)
        return xs, ys

    # Backlog: files waiting in smb_to_DPCUn and messages in the broker queues.
    fig, ax = plt.subplots(figsize=(10, 5))
    for pair in PAIRS:
        xs, ys = series(lambda s, p=pair: s["backlog"][p])
        ax.plot(xs, ys, color=COLOR[pair], linewidth=2, label="files waiting in smb_to_" + pair)
    xs, ys = series(lambda s: s["rabbitmq"]["rabbit_from_DPCU2"])
    ax.plot(xs, ys, color=COLOR["DPCU2"], linewidth=1, linestyle="--", label="RabbitMQ rabbit_from_DPCU2")
    xs, ys = series(lambda s: s["ibmmq"]["ibm_to_DPCU1"])
    ax.plot(xs, ys, color=COLOR["DPCU1"], linewidth=1, linestyle="--", marker="o", markersize=3,
            label="IBM MQ ibm_to_DPCU1")
    style(ax, "Backlog: messages waiting", "messages")
    ax.set_ylim(bottom=0)
    mark_events(ax, events, t0)
    ax.legend(frameon=False, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.16), ncol=3)
    graphs.append(("Backlog", save(fig, out, "backlog.png")))

    # Memory of the bridge: heap in use and resident set size of the process.
    fig, ax = plt.subplots(figsize=(10, 5))
    xs, ys = series(lambda s: s["bridge"]["heap"] / 2 ** 20)
    ax.plot(xs, ys, color="#257de0", linewidth=1.2, label="JVM heap in use")
    xs, ys = series(lambda s: s["omb_rss"] / 2 ** 20)
    ax.plot(xs, ys, color="#6a4ce2", linewidth=2, label="process RSS")
    xs, ys = series(lambda s: s["bridge"]["nonheap"] / 2 ** 20)
    ax.plot(xs, ys, color="#f47230", linewidth=1.2, label="JVM non-heap")
    style(ax, "Bridge memory (JVM option %s)" % settings.get("java_opts", ""), "MiB")
    ax.set_ylim(bottom=0)
    mark_events(ax, events, t0)
    ax.legend(frameon=False, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.16), ncol=3)
    graphs.append(("Bridge memory", save(fig, out, "memory.png")))

    # Memory of the containers.
    fig, ax = plt.subplots(figsize=(10, 5))
    names = sorted({n for s in samples for n in (s.get("containers") or {})})
    for i, name in enumerate(names[:len(EXTRA) + 3]):
        color = (list(COLOR.values()) + EXTRA)[i]
        # A gap shows the time when the container was down.
        xs, ys = checker.memory_series(samples, name, t0)
        ax.plot(xs, ys, color=color, linewidth=1.8, label=name)
    style(ax, "Container memory (a gap: the container was down)", "MiB")
    ax.set_ylim(bottom=0)
    mark_events(ax, events, t0)
    ax.legend(frameon=False, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.16), ncol=3)
    graphs.append(("Container memory", save(fig, out, "containers.png")))

    # Dead letters: count of the bridge and depth of the dead-letter queues.
    fig, ax = plt.subplots(figsize=(10, 5))
    xs, ys = series(lambda s: s["bridge"]["dead_letters_total"])
    ax.plot(xs, ys, color="#ec4647", linewidth=2, label="dead letters (bridge counter, all routes)")
    xs, ys = series(lambda s: s["rabbitmq"]["rabbit_dlq_DPCU2"])
    ax.plot(xs, ys, color=COLOR["DPCU2"], linewidth=1.2, linestyle="--", label="rabbit_dlq_DPCU2 depth")
    xs, ys = series(lambda s: s["ibmmq"]["ibm_dlq_to_DPCU1"] + s["ibmmq"]["ibm_dlq_from_DPCU1"])
    ax.plot(xs, ys, color=COLOR["DPCU1"], linewidth=1.2, linestyle="--", label="IBM MQ dead-letter queues depth")
    style(ax, "Dead letters", "messages")
    ax.set_ylim(bottom=0, top=max([5] + ys + [ax.get_ylim()[1]]))
    mark_events(ax, events, t0)
    ax.legend(frameon=False, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.16), ncol=3)
    graphs.append(("Dead letters", save(fig, out, "dead-letters.png")))

    # report.md
    lines = ["# Load test result: %s" % settings.get("name"), ""]
    if summary and summary.get("partial"):
        lines.append("**The run stopped before its end.** The summary comes from the files of the run. Messages sent "
                     "in the last 5 minutes that did not arrive are in flight, not lost.")
        lines.append("")
    lines.append("- Started: %s, run id `%s`" % (settings.get("started"), settings.get("run_id")))
    if settings.get("burst_every"):
        bursts = "burst of %d messages per pair every %.0f minutes" % (settings["burst_size"],
                                                                      settings["burst_every"] / 60)
    else:
        bursts = "no fixed bursts"
    if settings.get("plan_bursts"):
        bursts += ", %d bursts of the failure plan (%s messages per pair)" % (
            len(settings["plan_bursts"]), ", ".join(str(b[1]) for b in settings["plan_bursts"]))
    lines.append("- Traffic: %.0f minutes, base rate %.2f messages/s over all pairs, %s" % (
        settings["duration"] / 60, settings["rate"], bursts))
    if settings.get("vm") or settings.get("fault_cmd"):
        lines.append("- Bridge on the host `%s` (management %s)" % (settings.get("vm") or settings.get("fault_cmd"),
                                                                   settings.get("bridge_url")))
    else:
        lines.append("- Bridge configuration: `%s`, JVM `%s`" % (settings["config"], settings["java_opts"]))
    if settings.get("failure_plan"):
        lines.append("- Failure plan: `%s`" % os.path.basename(settings.get("failures") or ""))
    lines.append("")
    if summary:
        lines.append("Result: **%s**" % ("PASSED" if summary["passed"] else "FAILED"))
        lines.append("")
        lines.append("| Pair | Sent | Delivered | Lost | Duplicates | Out of order | Damaged | p50 | p95 | p99 | max |")
        lines.append("|---|---|---|---|---|---|---|---|---|---|---|")
        for pair in PAIRS:
            p = summary["pairs"].get(pair)
            if not p:
                continue
            lat = p["latency_ms"]
            fmt = lambda v: "-" if v is None else ("%.1f s" % (v / 1000))  # noqa: E731
            lines.append("| %s | %d | %d | %d | %d | %d | %d | %s | %s | %s | %s |" % (
                LABEL[pair], p["sent"], p["delivered"], len(p["lost"]), len(p["duplicates"]), p["out_of_order"],
                p["damaged"], fmt(lat["50"]), fmt(lat["95"]), fmt(lat["99"]), fmt(lat["100"])))
        lines.append("")
        if "dead_letters_total" in summary:
            lines.append("Dead letters counted by the bridge: %d. SMB write retries of the sender: %s." % (
                summary["dead_letters_total"], summary["send_retries"]))
        for pair in PAIRS:
            p = summary["pairs"].get(pair, {})
            for key in ("lost", "in_flight", "duplicates", "out_of_order_seqs", "unexpected"):
                if p.get(key):
                    lines.append("- %s %s: %s" % (pair, key, p[key][:50]))
        lines.append("")
    heap = [s["bridge"]["heap"] for s in samples if s.get("bridge")]
    rss = [s["omb_rss"] for s in samples if s.get("omb_rss")]
    if heap:
        lines.append("Bridge memory: heap in use max %.0f MiB%s." % (
            max(heap) / 2 ** 20, ", process RSS max %.0f MiB" % (max(rss) / 2 ** 20) if rss else ""))
        lines.append("")
    if FAULTS:
        lines.extend(fault_section(out, FAULTS, t0))
    journal = os.path.join(out, "omb-journal.log")
    if os.path.exists(journal):
        with open(journal, errors="replace") as f:
            problems = checker.log_problems(f)
        lines.append("## Warnings and errors of the bridge")
        lines.append("")
        lines.append("From `omb-journal.log`, counted by level, route and exception (the 20 most frequent).")
        lines.append("")
        lines.append("| Count | Level | Route | Exception or logger |")
        lines.append("|---|---|---|---|")
        for (level, route, what), count in problems:
            lines.append("| %d | %s | %s | `%s` |" % (count, level, route, what))
        if not problems:
            lines.append("| 0 | - | - | - |")
        lines.append("")
    lines.append("## Events")
    lines.append("")
    for e in events:
        if e["kind"] in ("send-retry",):
            continue
        lines.append("- %6.1f min `%s` %s" % ((int(e["t_ns"]) - t0) / 60e9, e["kind"], e["detail"]))
    retries = sum(1 for e in events if e["kind"] == "send-retry")
    if retries:
        lines.append("- %d `send-retry` events (the sender could not write to a share), see events.csv" % retries)
    lines.append("")
    for title, name in graphs:
        lines.append("## %s" % title)
        lines.append("")
        lines.append("![%s](%s)" % (title, name))
        lines.append("")
    with open(os.path.join(out, "report.md"), "w") as f:
        f.write("\n".join(lines))
    print("report:", os.path.join(out, "report.md"))


def fault_section(out, faults, t0, limit_s=120):
    """The fault table and the recovery summary of report.md. Also writes recovery.csv."""
    sent, received = checker.read_results(out)
    arrivals = checker.first_arrivals(received)
    rows = []
    lines = ["## Faults and recovery", "",
             "Recovery is the time from the end of a fault until all messages of the pair that were sent up to the "
             "end (from 5 minutes before the start) arrived. The limit is %d s." % limit_s, "",
             "| # | Start (min) | Length | Fault | Link or target | Values | Pair | Sent during | Recovery | "
             "Max latency | Result |",
             "|---|---|---|---|---|---|---|---|---|---|---|"]
    for i, f in enumerate(faults, start=1):
        for pair, r in checker.fault_recovery(f, sent, arrivals).items():
            ok = f["ok"] and r["complete"] and r["recovery_s"] <= limit_s
            rows.append({"fault": i, "pair": pair, "action": f["action"], "target": f["target"],
                         "start_min": round((f["start_ns"] - t0) / 60e9, 1),
                         "length_s": round((f["end_ns"] - f["start_ns"]) / 1e9), "values": f["values"],
                         "sent_during": r["sent_during"], "recovery_s": round(r["recovery_s"], 1),
                         "max_latency_s": None if r["max_latency_s"] is None else round(r["max_latency_s"], 1),
                         "complete": r["complete"], "ok": ok})
            lines.append("| %d | %.1f | %d s | %s | %s | %s | %s | %d | %.1f s | %s | %s |" % (
                i, rows[-1]["start_min"], rows[-1]["length_s"], f["action"], f["target"], f["values"] or "-", pair,
                r["sent_during"], r["recovery_s"],
                "-" if r["max_latency_s"] is None else "%.1f s" % r["max_latency_s"],
                "ok" if ok else ("**stopped during the fault**" if f["ok"] is None else
                                 "**incomplete**" if not r["complete"] else
                                 "**helper failed**" if not f["ok"] else "**slow**")))
    if rows:
        with open(os.path.join(out, "recovery.csv"), "w", newline="") as fh:
            writer = csv.DictWriter(fh, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    slow = sum(1 for r in rows if not r["ok"])
    lines.insert(2, "%d faults, %d fault and pair results, %d not ok." % (len(faults), len(rows), slow))
    lines.insert(3, "")
    lines.extend(["", "### Recovery per pair and fault", "", "| Pair | Fault | Count | Median | Max |",
                  "|---|---|---|---|---|"])
    for (pair, action), v in checker.recovery_summary(rows).items():
        lines.append("| %s | %s | %d | %.1f s | %.1f s |" % (LABEL.get(pair, pair), action, v["count"], v["median_s"],
                                                           v["max_s"]))
    lines.append("")
    return lines


if __name__ == "__main__":
    main(sys.argv[1])
