#!/usr/bin/env python3
"""Load, soak and failure test of the DPCU loopback setup (see docs/testing/load-test.md).

Writes test files into the shares smb_to_DPCU1..3 over SMB, collects them in smb_from_DPCU1..3 and
checks that every message arrives once, complete and in order. While the traffic runs, it records
metrics of the bridge and the containers and, if a failure plan is given, kills and restarts
containers and the bridge. The failure plan can also have network faults (delay, loss, rate, flap,
cut, reject) on the links between the bridge and the brokers. The helper dev/netfault/omb-netfault.sh
makes them on the bridge host, for example a VM (see docs/testing/network-fault-test.md). At the end
it writes the results and a report with graphs.

Needs: the compose stack with dev/loadtest/compose.loadtest.yml (the checker reads the shares from
the host), dev/loopback-setup.sh run once, the bridge jar in target/, Python 3.9+ with the
packages smbprotocol and matplotlib.
"""
import argparse
import csv
import json
import os
import random
import re
import shlex
import signal
import subprocess
import sys
import threading
import time
import urllib.request
import base64

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import checker  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PAIRS = ["DPCU1", "DPCU2", "DPCU3"]
ROUTES = ["DPCU1-smb-to-ibm", "DPCU1-ibm-to-smb", "DPCU2-smb-to-rabbit", "DPCU2-rabbit-to-smb",
          "DPCU3-smb-to-asb", "DPCU3-asb-to-smb"]
SMB_HOST, SMB_PORT, SMB_USER, SMB_PASSWORD = "localhost", 1445, "omb", "omb-secret"
SB_CONNECTION = ("Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;"
                 "SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;")
COMPOSE = ["docker", "compose", "-f", "docker-compose.yml", "-f", "dev/loadtest/compose.loadtest.yml",
           "--profile", "servicebus"]
TEMP_PREFIX = ".lt-tmp-"
# Full path: sudo on Rocky Linux has a secure_path without /usr/local/sbin.
HELPER = "/usr/local/sbin/omb-netfault"
OLD_ACTIONS = ("kill", "restart", "pause", "stop")
NETWORK_ACTIONS = ("delay", "loss", "rate", "flap", "cut", "reject")
NEEDS_NETEM = ("delay", "loss", "rate")
LINK_TARGETS = ("link-ibmmq", "link-rabbitmq", "link-servicebus", "link-samba", "link-all")
FAULT_VALUES = ("delay", "jitter", "loss", "rate", "down", "up")
# The PostgreSQL container of the RHEL role on the bridge host (a systemd service).
VM_DATABASE = "omb-postgres"


def now_ns():
    return time.time_ns()


def parse_duration(text):
    """'90m', '2h', '30s' or seconds as a number."""
    match = re.fullmatch(r"(\d+(?:\.\d+)?)([smh]?)", text.strip())
    if not match:
        raise argparse.ArgumentTypeError("not a duration: %s" % text)
    return float(match.group(1)) * {"": 1, "s": 1, "m": 60, "h": 3600}[match.group(2)]


class Recorder:
    """Thread-safe CSV and JSON-lines files of one run."""

    def __init__(self, out):
        self.out = out
        self.lock = threading.Lock()
        self.files = {}
        self.writers = {}
        self.t0_ns = now_ns()

    def row(self, name, header, values):
        with self.lock:
            if name not in self.writers:
                f = open(os.path.join(self.out, name), "w", newline="")
                self.files[name] = f
                self.writers[name] = csv.writer(f)
                self.writers[name].writerow(header)
            self.writers[name].writerow(values)
            self.files[name].flush()

    def event(self, kind, detail=""):
        print("[%7.1fs] %s %s" % ((now_ns() - self.t0_ns) / 1e9, kind, detail), flush=True)
        self.row("events.csv", ["t_ns", "kind", "detail"], [now_ns(), kind, detail])

    def sample(self, record):
        with self.lock:
            if "samples.jsonl" not in self.files:
                self.files["samples.jsonl"] = open(os.path.join(self.out, "samples.jsonl"), "w")
            self.files["samples.jsonl"].write(json.dumps(record) + "\n")
            self.files["samples.jsonl"].flush()

    def close(self):
        with self.lock:
            for f in self.files.values():
                f.close()


class Bridge:
    """The bridge process: started, killed and restarted by the test."""

    def __init__(self, args, rec):
        self.args = args
        self.rec = rec
        self.proc = None
        self.starts = 0
        self.lock = threading.Lock()

    def env(self):
        env = dict(os.environ)
        env["OMB_LOOPBACK_SMB_PASSWORD"] = SMB_PASSWORD
        env["OMB_LOOPBACK_SB_CONNECTION"] = SB_CONNECTION
        env["SPRING_CONFIG_ADDITIONALLOCATION"] = self.args.config
        return env

    def start(self):
        with self.lock:
            self.starts += 1
            jar = self.args.jar
            log = open(os.path.join(self.rec.out, "omb-%d.log" % self.starts), "w")
            cmd = ["java"] + shlex.split(self.args.java_opts) + ["-jar", jar]
            self.proc = subprocess.Popen(cmd, cwd=REPO, env=self.env(), stdout=log, stderr=subprocess.STDOUT)
            self.rec.event("omb-start", "pid %d, log omb-%d.log" % (self.proc.pid, self.starts))
        deadline = time.time() + 180
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError("bridge stopped during start, see omb-%d.log" % self.starts)
            if http_status("http://localhost:8081/actuator/health/readiness") == 200:
                self.rec.event("omb-ready")
                return
            time.sleep(1)
        raise RuntimeError("bridge not ready after 180 s")

    def stop(self, sig):
        with self.lock:
            if self.proc is None or self.proc.poll() is not None:
                return
            self.rec.event("omb-signal", signal.Signals(sig).name)
            self.proc.send_signal(sig)
            try:
                self.proc.wait(timeout=60)
            except subprocess.TimeoutExpired:
                self.rec.event("omb-signal", "SIGKILL after 60 s")
                self.proc.kill()
                self.proc.wait()
            self.rec.event("omb-stopped", "exit %s" % self.proc.returncode)

    def restart(self):
        self.stop(signal.SIGTERM)
        self.start()

    def pid(self):
        p = self.proc
        return p.pid if p is not None and p.poll() is None else None


def clock_difference(runner):
    """Seconds that the clock of the bridge host is ahead of this computer (negative: behind), or None."""
    before = time.time()
    out = runner.output("date", "+%s.%N", timeout=30)
    after = time.time()
    try:
        return float(out.strip()) - (before + after) / 2
    except (AttributeError, ValueError):
        return None


def has_network_faults(plan):
    """True when the failure plan has a step for the fault helper omb-netfault."""
    return any(step[1] in NETWORK_ACTIONS for step in plan)


def bridge_host_problem(runner, plan):
    """The reason to stop before the run when the bridge host is not ready, or None.

    The fault helper is necessary only for network faults. Other plans only need the connection.
    """
    prefix = " ".join(runner.prefix) if hasattr(runner, "prefix") else ""
    if has_network_faults(plan):
        if not runner.run(HELPER, "clear", "all", quiet=True):
            return "cannot run omb-netfault on the bridge host: check SSH (%s) and the helper" % prefix
    elif not runner.run("true", quiet=True):
        return "cannot connect to the bridge host: check SSH (%s)" % prefix
    problem = clock_problem(clock_difference(runner))
    if problem:
        return problem
    if any(step[1] in NEEDS_NETEM for step in plan) and not runner.run(HELPER, "check", quiet=True):
        return ("the bridge host has no netem: install kernel-modules-extra and reboot "
                "(see docs/testing/network-fault-test.md)")
    return None


def clock_problem(difference, tolerance=2.0):
    """The reason to stop when the clock of the bridge host is wrong, or None."""
    if difference is None or abs(difference) <= tolerance:
        return None
    return ("the clock of the bridge host is %.0f s %s this computer. The times of the results are then wrong. "
            "On the bridge host, run: sudo chronyc makestep (see docs/testing/network-fault-test.md)"
            % (abs(difference), "behind" if difference < 0 else "ahead of"))


class FaultRunner:
    """Runs the fault helper and systemctl on the bridge host, over SSH or with another command."""

    def __init__(self, prefix, rec=None):
        self.prefix = prefix
        self.rec = rec

    @staticmethod
    def for_args(vm, fault_cmd, rec=None):
        if fault_cmd:
            return FaultRunner(shlex.split(fault_cmd), rec)
        if vm:
            return FaultRunner(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15",
                                vm, "sudo"], rec)
        return None

    def output(self, *args, timeout=300):
        """The standard output of a command, or None when it failed."""
        try:
            result = subprocess.run(self.prefix + list(args), capture_output=True, text=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            return None
        return result.stdout if result.returncode == 0 else None

    def run(self, *args, timeout=90, retries=3, quiet=False):
        """True when the command worked. A failed SSH connection gets more attempts."""
        for attempt in range(1, retries + 1):
            try:
                result = subprocess.run(self.prefix + list(args), capture_output=True, text=True, timeout=timeout)
                if result.returncode == 0:
                    return True
                error = (result.stderr or result.stdout).strip()[-300:]
                # 255 is an SSH error (for example no connection): try again. Other codes come from the command.
                if result.returncode != 255:
                    break
            except subprocess.TimeoutExpired:
                error = "no answer after %d s" % timeout
            time.sleep(min(10, 2 * attempt))
        if self.rec and not quiet:
            self.rec.event("chaos-error", "%s: %s" % (" ".join(args), error))
        return False


class RemoteBridge:
    """The bridge in a VM, as a systemd service (the Quadlet service omb.service of the RHEL role)."""

    def __init__(self, runner, rec, url, ready=None, service="omb.service"):
        self.runner, self.rec, self.url, self.service = runner, rec, url, service
        self.ready = ready or (lambda u: http_status(u + "/actuator/health/readiness") == 200)

    def stop(self, sig):
        self.rec.event("omb-signal", "%s (systemctl)" % signal.Signals(sig).name)
        if sig == signal.SIGKILL:
            self.runner.run("systemctl", "kill", "--signal=SIGKILL", self.service)
        # The service restarts after a kill (Restart=always): stop it for the down time.
        self.runner.run("systemctl", "stop", self.service)
        self.rec.event("omb-stopped")

    def start(self):
        self.runner.run("systemctl", "start", self.service, timeout=400)
        self.wait_ready()

    def restart(self):
        self.runner.run("systemctl", "restart", self.service, timeout=400)
        self.wait_ready()

    def wait_ready(self):
        deadline = time.time() + 400
        while time.time() < deadline:
            if self.ready(self.url):
                self.rec.event("omb-ready")
                return
            time.sleep(2)
        self.rec.event("chaos-error", "bridge not ready after 400 s")

    def pid(self):
        return None


def http_status(url):
    try:
        with urllib.request.urlopen(url, timeout=5) as response:
            return response.status
    except Exception:  # noqa: BLE001 - any failure means "not ready"
        return None


def http_text(url, auth=None, timeout=5):
    request = urllib.request.Request(url)
    if auth:
        request.add_header("Authorization", "Basic " + base64.b64encode(auth.encode()).decode())
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read().decode()


def compose(*args, check=True, timeout=300):
    return subprocess.run(COMPOSE + list(args), cwd=REPO, capture_output=True, text=True, check=check,
                          timeout=timeout)


class Sender(threading.Thread):
    """Writes the test files of one pair over SMB at the planned times."""

    def __init__(self, pair, plan, run, rec, start_at, seed):
        super().__init__(name="send-" + pair, daemon=True)
        self.pair, self.plan, self.run_id, self.rec, self.start_at = pair, plan, run, rec, start_at
        self.rng = random.Random(seed)
        self.sent = {}
        self.errors = 0
        self.stop_flag = False

    def run(self):
        import smbclient
        share = r"\\%s\smb_to_%s" % (SMB_HOST, self.pair)
        for seq, offset in enumerate(self.plan, start=1):
            if self.stop_flag:
                return
            delay = self.start_at + offset - time.time()
            if delay > 0:
                time.sleep(delay)
            name = "lt-%s-%s-%07d.txt" % (self.run_id, self.pair, seq)
            size = checker.message_size(self.rng)
            attempt = 0
            while not self.stop_flag:
                payload = checker.make_payload(self.run_id, self.pair, seq, size, self.rng, sent_ns=now_ns())
                try:
                    # Written under a hidden name and renamed when complete, as a careful producer does.
                    # The bridge skips hidden files, so it never reads a file that is not complete.
                    temp = share + "\\" + TEMP_PREFIX + name
                    with smbclient.open_file(temp, mode="wb", port=SMB_PORT, username=SMB_USER,
                                             password=SMB_PASSWORD) as f:
                        f.write(payload)
                    smbclient.rename(temp, share + "\\" + name, port=SMB_PORT, username=SMB_USER,
                                     password=SMB_PASSWORD)
                    break
                except Exception as e:  # noqa: BLE001 - the share may be down during a failure test
                    attempt += 1
                    self.errors += 1
                    if attempt == 1 or attempt % 30 == 0:
                        self.rec.event("send-retry", "%s seq %d: %s" % (self.pair, seq, str(e)[:160]))
                    try:
                        smbclient.reset_connection_cache()
                    except Exception:  # noqa: BLE001
                        pass
                    time.sleep(min(10, 0.5 * attempt))
            header = checker.parse_payload(payload)
            self.sent[seq] = header.sent_ns
            self.rec.row("sent.csv", ["pair", "seq", "sent_ns", "size", "file"],
                         [self.pair, seq, header.sent_ns, size, name])


class Collector(threading.Thread):
    """Reads every file the bridge writes into smb_from_DPCUn on the host and removes it."""

    def __init__(self, loopback_dir, run, rec):
        super().__init__(name="collect", daemon=True)
        self.dir, self.run_id, self.rec = loopback_dir, run, rec
        self.received = []
        self.foreign = set()
        self.stop_flag = False
        self.last_arrival = time.time()

    def scan_once(self):
        for pair in PAIRS:
            folder = os.path.join(self.dir, "smb_from_" + pair)
            try:
                entries = list(os.scandir(folder))
            except FileNotFoundError:
                continue
            for entry in entries:
                if entry.name.startswith(".") or not entry.is_file():
                    continue
                try:
                    stat = entry.stat()
                    with open(entry.path, "rb") as f:
                        data = f.read()
                except FileNotFoundError:
                    continue
                header = checker.parse_payload(data)
                if header is None or header.run != self.run_id:
                    self.foreign.add(entry.name)
                    if header is not None:
                        os.remove(entry.path)  # left over from an earlier run
                    continue
                item = checker.Received(header.pair, header.seq, stat.st_mtime_ns, header.intact, entry.name)
                self.received.append(item)
                self.last_arrival = time.time()
                self.rec.row("received.csv", ["pair", "seq", "arrived_ns", "detected_ns", "intact", "file"],
                             [item.pair, item.seq, item.arrived_ns, now_ns(), int(item.intact), item.file])
                os.remove(entry.path)

    def run(self):
        while not self.stop_flag:
            self.scan_once()
            time.sleep(0.5)
        self.scan_once()


class Sampler(threading.Thread):
    """Records bridge metrics, backlogs, queue depths and container resources."""

    METRIC = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+([-+0-9.eEInfNa]+)')

    def __init__(self, args, rec, bridge, interval):
        super().__init__(name="sample", daemon=True)
        self.args, self.rec, self.bridge, self.interval = args, rec, bridge, interval
        self.stop_flag = False
        self.slow = {}
        self.dead_letters_offset = 0.0
        self.last_dead_letters = 0.0

    def bridge_metrics(self):
        try:
            text = http_text(self.args.bridge_url + "/actuator/prometheus")
        except Exception:  # noqa: BLE001 - bridge down during a failure test
            return None
        out = {"heap": 0.0, "nonheap": 0.0, "routes": {}, "inflight": 0.0, "dead_letters": 0.0}
        for line in text.splitlines():
            m = self.METRIC.match(line)
            if not m:
                continue
            name, labels, value = m.group(1), m.group(2) or "", float(m.group(3))
            if name == "jvm_memory_used_bytes":
                out["heap" if 'area="heap"' in labels else "nonheap"] += value
            elif name == "process_cpu_usage":
                out["cpu"] = value
            elif name == "jvm_threads_live_threads":
                out["threads"] = value
            elif name == "omb_dead_letters_total":
                out["dead_letters"] += value
            elif name in ("camel_exchanges_total", "camel_exchanges_failed_total",
                          "camel_exchanges_external_redeliveries_total"):
                route = re.search(r'routeId="([^"]*)"', labels)
                if route and route.group(1) in ROUTES:
                    out["routes"].setdefault(route.group(1), {})[name.replace("camel_exchanges_", "")] = value
            elif name == "camel_exchanges_inflight":
                route = re.search(r'routeId="([^"]*)"', labels)
                if route and route.group(1) in ROUTES:
                    out["inflight"] += value
        # The counter starts at 0 again after a bridge restart: keep a running total.
        if out["dead_letters"] < self.last_dead_letters:
            self.dead_letters_offset += self.last_dead_letters
        self.last_dead_letters = out["dead_letters"]
        out["dead_letters_total"] = self.dead_letters_offset + out["dead_letters"]
        return out

    def backlog(self):
        counts = {}
        for pair in PAIRS:
            folder = os.path.join(self.args.loopback, "smb_to_" + pair)
            try:
                counts[pair] = sum(1 for e in os.scandir(folder) if e.is_file() and not e.name.startswith("."))
            except FileNotFoundError:
                counts[pair] = None
        return counts

    def rabbit_depths(self):
        try:
            queues = json.loads(http_text("http://localhost:15672/api/queues/%2F", auth="omb:omb-secret"))
            return {q["name"]: q.get("messages", 0) for q in queues if "DPCU" in q["name"]}
        except Exception:  # noqa: BLE001
            return None

    def slow_loop(self):
        while not self.stop_flag:
            self.slow = {"containers": container_stats(), "ibmmq": ibmmq_depths()}
            time.sleep(30)

    def run(self):
        threading.Thread(target=self.slow_loop, name="sample-slow", daemon=True).start()
        while not self.stop_flag:
            record = {"t_ns": now_ns(), "bridge": self.bridge_metrics(), "backlog": self.backlog(),
                      "rabbitmq": self.rabbit_depths()}
            pid = self.bridge.pid()
            if pid:
                record["omb_rss"] = process_rss(pid)
            if self.slow:
                record.update(self.slow)
                self.slow = {}
            self.rec.sample(record)
            time.sleep(self.interval)


def process_rss(pid):
    try:
        with open("/proc/%d/status" % pid) as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1]) * 1024
    except OSError:
        return None
    return None


def container_stats():
    try:
        out = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{json .}}"],
                             capture_output=True, text=True, timeout=60).stdout
    except subprocess.TimeoutExpired:
        return None
    stats = {}
    for line in out.splitlines():
        item = json.loads(line)
        name = re.sub(r"^omb-dev-|-\d+$", "", item["Name"])
        stats[name] = {"mem": parse_bytes(item["MemUsage"].split("/")[0]), "cpu": float(item["CPUPerc"].rstrip("%") or 0)}
    return stats


def parse_bytes(text):
    m = re.match(r"([0-9.]+)\s*([KMGT]?i?B)", text.strip())
    if not m:
        return None
    unit = {"B": 1, "KiB": 1024, "MiB": 1024 ** 2, "GiB": 1024 ** 3, "TiB": 1024 ** 4,
            "kB": 1000, "KB": 1000, "MB": 1000 ** 2, "GB": 1000 ** 3}.get(m.group(2), 1)
    return float(m.group(1)) * unit


def ibmmq_depths():
    queues = ["ibm_to_DPCU1", "ibm_dlq_to_DPCU1", "ibm_dlq_from_DPCU1"]
    mqsc = "".join("DISPLAY QLOCAL('%s') CURDEPTH\n" % q for q in queues)
    try:
        out = subprocess.run(COMPOSE + ["exec", "-T", "ibmmq", "runmqsc", "QM1"], cwd=REPO, input=mqsc,
                             capture_output=True, text=True, timeout=30).stdout
    except subprocess.TimeoutExpired:
        return None
    depths = {}
    for name, depth in re.findall(r"QUEUE\(([^)]+)\)\s+TYPE\(QLOCAL\)\s+CURDEPTH\((\d+)\)", out):
        depths[name] = int(depth)
    return depths or None


def parse_plan(path):
    """The steps and the bursts of a failure plan file.

    Steps: (at, action, target, down, values), sorted by time. Bursts: (at, messages per pair).
    """
    steps, bursts = [], []
    with open(path) as f:
        for line in f:
            line = line.split("#", 1)[0].strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) < 3:
                raise ValueError("bad failure plan line: %s" % line)
            at, action, target = parse_duration(parts[0]), parts[1], parts[2]
            if action == "burst":
                if target != "all" or len(parts) != 4 or not parts[3].isdigit():
                    raise ValueError("a burst line is '<at> burst all <messages per pair>': %s" % line)
                bursts.append((int(at), int(parts[3])))
                continue
            rest = parts[3:]
            down = 0
            if rest and "=" not in rest[0]:
                down = parse_duration(rest.pop(0))
            values = {}
            for item in rest:
                key, sep, value = item.partition("=")
                if not sep or key not in FAULT_VALUES or not value:
                    raise ValueError("bad value '%s' in failure plan line: %s" % (item, line))
                values[key] = value
            if action in NETWORK_ACTIONS:
                if target not in LINK_TARGETS:
                    raise ValueError("unknown link '%s' (%s): %s" % (target, ", ".join(LINK_TARGETS), line))
                if not down:
                    raise ValueError("a network fault needs a length: %s" % line)
                if action in NEEDS_NETEM + ("flap",):
                    needed = {"delay": ["delay"], "loss": ["loss"], "rate": ["rate"], "flap": ["down", "up"]}[action]
                    if any(k not in values for k in needed):
                        raise ValueError("%s needs %s: %s" % (action, " and ".join(k + "=" for k in needed), line))
            elif action in OLD_ACTIONS:
                if values:
                    raise ValueError("%s takes no values: %s" % (action, line))
                if target == VM_DATABASE and action != "kill":
                    raise ValueError("%s on the bridge host takes only kill: %s" % (VM_DATABASE, line))
            else:
                raise ValueError("unknown action '%s': %s" % (action, line))
            steps.append((int(at) if at == int(at) else at, action, target, int(down) if down == int(down) else down,
                          values))
    if not steps and not bursts:
        # For example, faultplan.py stopped with an error and wrote nothing.
        raise ValueError("the failure plan %s has no steps" % path)
    steps.sort(key=lambda step: step[0])
    return steps, sorted(bursts)


class Chaos(threading.Thread):
    """Runs the failure plan: one action per line, '<at> <action> <target> [<down>] [<name>=<value> ...]'.

    Actions:
      kill <service> <down>     docker compose kill -s KILL, wait <down>, start again
      restart <service>         docker compose restart (graceful stop, then start)
      pause <service> <down>    docker compose pause, wait <down>, unpause (a hung server)
      kill omb <down>           kill -9 the bridge, wait <down>, start it again
      kill omb-postgres <down>  kill -9 the database of the role on the bridge host; systemd starts
                                it again; wait <down>, make sure that it runs, wait for the bridge
      stop omb <down>           SIGTERM the bridge (graceful), wait <down>, start it again
      restart omb               stop the bridge (graceful) and start it again
      delay|loss|rate|flap|cut|reject link-<name> <down> [values]
                                a network fault on the bridge host for <down>, with omb-netfault
    """

    def __init__(self, plan, rec, bridge, start_at, runner=None, sleep=time.sleep):
        super().__init__(name="chaos", daemon=True)
        self.plan, self.rec, self.bridge, self.start_at = plan, rec, bridge, start_at
        self.runner, self.sleep = runner, sleep
        self.stop_flag = False

    @staticmethod
    def parse(path):
        return parse_plan(path)[0]

    def run(self):
        for at, action, target, down, values in self.plan:
            delay = self.start_at + at - time.time()
            if delay > 0:
                time.sleep(delay)
            if self.stop_flag:
                return
            try:
                self.step(action, target, down, values)
            except Exception as e:  # noqa: BLE001 - keep the test running, record the problem
                self.rec.event("chaos-error", "%s %s: %s" % (action, target, e))

    def step(self, action, target, down, values=None):
        values = values or {}
        text = " ".join("%s=%s" % kv for kv in values.items())
        label = "%s %s%s%s" % (action, target, " %ds" % down if down else "", " " + text if text else "")
        self.rec.event("chaos-begin", label)
        start_ns = now_ns()
        ok = True
        if action in NETWORK_ACTIONS:
            ok = self.network_fault(action, target[len("link-"):], down, values)
            if not ok:
                self.rec.event("chaos-error", "%s: the fault helper failed" % label)
        elif target == VM_DATABASE:
            self.kill_vm_database(down)
        elif target == "omb":
            if action == "restart":
                self.bridge.restart()
            else:
                self.bridge.stop(signal.SIGKILL if action == "kill" else signal.SIGTERM)
                self.sleep(down)
                self.bridge.start()
        else:
            if action == "kill":
                compose("kill", "-s", "KILL", target)
                self.sleep(down)
                compose("start", target)
            elif action == "restart":
                compose("restart", target)
            elif action == "pause":
                compose("pause", target)
                self.sleep(down)
                compose("unpause", target)
            self.wait_healthy(target)
            if target == "samba" and action != "pause":
                # The samba image writes a new configuration at each start: create the shares again.
                subprocess.run([os.path.join(REPO, "dev", "loopback-setup.sh")], cwd=REPO, capture_output=True,
                               text=True, timeout=600, check=True)
                self.rec.event("chaos-info", "loopback shares created again")
        self.rec.row("faults.csv", ["start_ns", "end_ns", "action", "target", "length_s", "values", "ok"],
                     [start_ns, now_ns(), action, target, down, text, int(ok)])
        self.rec.event("chaos-end", label)

    def network_fault(self, action, link, down, values):
        if self.runner is None:
            raise RuntimeError("a network fault needs --vm or --fault-cmd")
        args = ["%s=%s" % kv for kv in values.items()]
        ok = self.runner.run(HELPER, "apply", link, action, str(int(down)), *args)
        if ok:
            self.sleep(down)
        if not self.runner.run(HELPER, "clear", link):
            ok = False
        return ok

    def kill_vm_database(self, down):
        if self.runner is None:
            raise RuntimeError("%s needs --vm or --fault-cmd" % VM_DATABASE)
        service = VM_DATABASE + ".service"
        self.runner.run("systemctl", "kill", "--signal=SIGKILL", service)
        self.sleep(down)
        # Restart=always starts the database again. start does nothing when it runs already.
        self.runner.run("systemctl", "start", service, timeout=400)
        if isinstance(self.bridge, RemoteBridge):
            self.bridge.wait_ready()

    def cleanup(self):
        """Removes all network faults (at the end of the run and after Ctrl-C)."""
        if self.runner is not None and has_network_faults(self.plan):
            self.runner.run(HELPER, "clear", "all")

    def wait_healthy(self, target):
        if target == "omb":
            return
        deadline = time.time() + 300
        while time.time() < deadline:
            out = compose("ps", "--format", "{{.Service}} {{.Status}}", check=False).stdout
            line = next((l for l in out.splitlines() if l.split(" ")[0] == target), "")
            if "Up" in line and "starting" not in line and "unhealthy" not in line and "Paused" not in line:
                return
            time.sleep(2)
        self.rec.event("chaos-error", "%s not healthy after 300 s" % target)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--name", default="run", help="name of the run (folder name and file prefix)")
    parser.add_argument("--duration", type=parse_duration, default=parse_duration("10m"),
                        help="how long traffic is sent, e.g. 90m (default 10m)")
    parser.add_argument("--rate", type=float, default=100_000 / 86_400,
                        help="base rate in messages per second over all pairs (default 1.16 = 100,000 a day)")
    parser.add_argument("--burst-every", type=parse_duration, default=parse_duration("15m"),
                        help="time between bursts, 0 = no bursts (default 15m)")
    parser.add_argument("--burst-size", type=int, default=300, help="messages per pair in one burst (default 300)")
    parser.add_argument("--failures", help="failure plan file (see dev/loadtest/failures-*.txt)")
    parser.add_argument("--drain-idle", type=parse_duration, default=parse_duration("5m"),
                        help="after the traffic, stop waiting when nothing arrived for this long (default 5m)")
    parser.add_argument("--drain-max", type=parse_duration, default=parse_duration("30m"),
                        help="longest wait after the traffic (default 30m)")
    parser.add_argument("--config", default="file:config/loopback-test.yml,file:config/dev-local.yml",
                        help="SPRING_CONFIG_ADDITIONALLOCATION of the bridge")
    parser.add_argument("--jar", help="bridge jar (default: target/omb-<version>.jar)")
    parser.add_argument("--java-opts", default="-Xmx512m", help="JVM options of the bridge (default -Xmx512m)")
    parser.add_argument("--external-bridge", action="store_true",
                        help="use a bridge that runs already (no 'omb' steps in the failure plan)")
    parser.add_argument("--vm", help="SSH target of the bridge host (a VM with omb.service and omb-netfault), "
                                     "for example omb-vm; implies a bridge that runs already")
    parser.add_argument("--fault-cmd", help="command prefix for omb-netfault and systemctl instead of SSH, "
                                            "for example 'docker exec omb-vm'")
    parser.add_argument("--bridge-url", default="http://localhost:8081",
                        help="management address of the bridge (metrics, readiness)")
    parser.add_argument("--loopback", default=os.environ.get("OMB_LOADTEST_LOOPBACK",
                                                             os.path.join(REPO, "target", "loadtest", "loopback")),
                        help="host folder mounted as /loopback in the samba container")
    parser.add_argument("--out", help="result folder (default target/loadtest/<name>-<time>)")
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--sample-every", type=float, default=5.0, help="seconds between metric samples")
    args = parser.parse_args()

    run_id = "%s%s" % (args.name, time.strftime("%H%M%S"))
    args.out = args.out or os.path.join(REPO, "target", "loadtest", "%s-%s" % (args.name, time.strftime("%Y%m%d-%H%M%S")))
    os.makedirs(args.out, exist_ok=True)
    remote = bool(args.vm or args.fault_cmd)
    if remote:
        args.external_bridge = True
    if not args.jar and not args.external_bridge:
        jars = sorted(f for f in os.listdir(os.path.join(REPO, "target"))
                      if re.fullmatch(r"omb-[0-9.]+\.jar", f))
        if not jars:
            sys.exit("no target/omb-<version>.jar: run mvn -DskipTests package first")
        args.jar = os.path.join(REPO, "target", jars[-1])
    for pair in PAIRS:
        if not os.path.isdir(os.path.join(args.loopback, "smb_from_" + pair)):
            sys.exit("%s/smb_from_%s missing: start the stack with dev/loadtest/compose.loadtest.yml and run "
                     "dev/loopback-setup.sh" % (args.loopback, pair))
    try:
        plan, plan_bursts = parse_plan(args.failures) if args.failures else ([], [])
    except (OSError, ValueError) as e:
        sys.exit("failure plan: %s" % e)
    if args.external_bridge and not remote and any(step[2] == "omb" for step in plan):
        sys.exit("--external-bridge cannot run the 'omb' steps of the failure plan (use --vm)")
    if not remote and any(step[1] in NETWORK_ACTIONS for step in plan):
        sys.exit("the network faults of the failure plan need --vm or --fault-cmd")

    rec = Recorder(args.out)
    runner = FaultRunner.for_args(args.vm, args.fault_cmd, rec)
    if runner is not None:
        problem = bridge_host_problem(runner, plan)
        if problem:
            sys.exit(problem)
    settings = {k: v for k, v in vars(args).items()}
    settings.update(run_id=run_id, failure_plan=plan, plan_bursts=plan_bursts,
                    started=time.strftime("%Y-%m-%dT%H:%M:%S%z"))
    with open(os.path.join(args.out, "settings.json"), "w") as f:
        json.dump(settings, f, indent=2)
    print("results in", args.out, flush=True)

    bridge = RemoteBridge(runner, rec, args.bridge_url) if remote else Bridge(args, rec)
    if not args.external_bridge:
        bridge.start()
    # A stop of the test (SIGTERM, for example from a closed terminal) removes the faults as Ctrl-C does.
    signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt()))
    collector = Collector(args.loopback, run_id, rec)
    collector.start()
    sampler = Sampler(args, rec, bridge, args.sample_every)
    sampler.start()

    start_at = time.time() + 2
    rec.event("traffic-begin", "%.0f s, %.2f msg/s, burst %d per pair every %.0f s"
              % (args.duration, args.rate, args.burst_size, args.burst_every))
    senders = []
    for i, pair in enumerate(PAIRS):
        traffic = checker.traffic_plan(args.duration, args.rate / len(PAIRS), args.burst_every, args.burst_size,
                                       random.Random(args.seed * 100 + i), extra_bursts=plan_bursts)
        senders.append(Sender(pair, traffic, run_id, rec, start_at, args.seed * 1000 + i))
    import smbclient
    # One SMB session for all senders, opened before they start (parallel first logins collide).
    smbclient.register_session(SMB_HOST, username=SMB_USER, password=SMB_PASSWORD, port=SMB_PORT)
    for s in senders:
        s.start()
    chaos = Chaos(plan, rec, bridge, start_at, runner=runner)
    chaos.start()

    try:
        for s in senders:
            s.join()
        rec.event("traffic-end", "%d messages sent" % sum(len(s.sent) for s in senders))
        chaos.join()
        total = sum(len(s.sent) for s in senders)
        drain_start = time.time()
        while time.time() - drain_start < args.drain_max:
            delivered = len({(r.pair, r.seq) for r in collector.received if r.intact})
            if delivered >= total:
                break
            if time.time() - collector.last_arrival > args.drain_idle:
                rec.event("drain-idle", "nothing arrived for %.0f s" % args.drain_idle)
                break
            time.sleep(2)
        rec.event("drain-end", "%.0f s after the traffic" % (time.time() - drain_start))
        time.sleep(3)
    except KeyboardInterrupt:
        rec.event("interrupted")
        for s in senders:
            s.stop_flag = True
    finally:
        chaos.stop_flag = True
        chaos.cleanup()
        collector.stop_flag = True
        collector.join()
        sampler.stop_flag = True
        time.sleep(1)

    sent = {s.pair: s.sent for s in senders}
    summary = checker.summarise(sent, collector.received, run_id)
    summary.update(send_retries={s.pair: s.errors for s in senders}, foreign_files=len(collector.foreign),
                   dead_letters_total=sampler.dead_letters_offset + sampler.last_dead_letters)
    with open(os.path.join(args.out, "summary.json"), "w") as f:
        json.dump(summary, f, indent=2)
    if not args.external_bridge:
        bridge.stop(signal.SIGTERM)
    if runner is not None:
        # The log of the bridge in the VM, for the error summary of the report.
        journal = runner.output("journalctl", "-u", "omb.service", "-o", "short-iso", "--no-pager",
                                "--since", "@%d" % int(rec.t0_ns / 1e9))
        if journal is not None:
            with open(os.path.join(args.out, "omb-journal.log"), "w") as f:
                f.write(journal)
    rec.close()
    print(json.dumps(summary, indent=2))
    subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "report.py"), args.out])
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
