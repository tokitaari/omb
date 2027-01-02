#!/usr/bin/env python3
"""Load test of the web UI and the configuration API while the routes carry traffic.

Run it next to dev/loadtest/loadtest.py (see docs/testing/load-test.md, "API and web UI"):

  - UI users with HTTP Basic: viewers load the overview, operators the dead-letter pages, admins
    the audit log and the configuration page.
  - Script clients with bearer tokens (OAuth2 client credentials from the Keycloak of the compose
    profile keycloak): read the configuration and its versions and validate it.
  - One admin applies a configuration change every --apply-every seconds (PUT /api/config): each
    change touches one route, so the bridge restarts that route while it carries traffic.
  - Dead-letter scenario: IBM MQ refuses puts to ibm_to_DPCU1 for --dlq-outage seconds, so the
    route DPCU1-smb-to-ibm parks messages in its dead-letter queue (3 retries); then an operator
    resends all of them through the web UI while the traffic runs.

Every request is written to requests.csv; summary-api.json has counts, errors and latencies.
Needs the bridge in database mode (dev/loadtest/api-load.yml) and the Python package requests.
"""
import argparse
import csv
import json
import os
import random
import re
import subprocess
import sys
import threading
import time

import requests

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import checker  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
ROUTES = ["DPCU1-smb-to-ibm", "DPCU1-ibm-to-smb", "DPCU2-smb-to-rabbit", "DPCU2-rabbit-to-smb",
          "DPCU3-smb-to-asb", "DPCU3-asb-to-smb"]
USERS = {"viewer": ("vera", "vera-pass"), "operator": ("otto", "otto-pass"), "admin": ("ada", "ada-pass")}
CLIENT_ID, CLIENT_SECRET = "omb-loadtest", "omb-loadtest-secret"
COMPOSE = ["docker", "compose", "-f", "docker-compose.yml", "-f", "dev/loadtest/compose.loadtest.yml"]


class Log:
    def __init__(self, out):
        self.lock = threading.Lock()
        self.f = open(os.path.join(out, "requests.csv"), "w", newline="")
        self.w = csv.writer(self.f)
        self.w.writerow(["t_ns", "client", "request", "status", "ms"])
        self.rows = []
        self.events = open(os.path.join(out, "api-events.csv"), "w", newline="")
        self.ew = csv.writer(self.events)
        self.ew.writerow(["t_ns", "kind", "detail"])
        self.t0 = time.time()

    def request(self, client, label, status, ms):
        with self.lock:
            row = (time.time_ns(), client, label, status, round(ms, 1))
            self.w.writerow(row)
            self.rows.append(row)

    def event(self, kind, detail=""):
        print("[%7.1fs] %s %s" % (time.time() - self.t0, kind, detail), flush=True)
        with self.lock:
            self.ew.writerow([time.time_ns(), kind, detail])
            self.events.flush()

    def close(self):
        self.f.close()
        self.events.close()


def timed(log, client, label, call, ok=(200, 302)):
    start = time.perf_counter()
    try:
        response = call()
        status = response.status_code
    except requests.RequestException as e:
        response, status = None, "error:" + type(e).__name__
    log.request(client, label, status, (time.perf_counter() - start) * 1000)
    return response if status in ok else None


def keycloak_client(keycloak):
    """Creates the confidential client omb-loadtest with the role omb-admin and the audience omb-api."""
    token = requests.post(keycloak + "/realms/master/protocol/openid-connect/token",
                          data={"grant_type": "password", "client_id": "admin-cli", "username": "admin",
                                "password": "admin"}, timeout=30).json()["access_token"]
    h = {"Authorization": "Bearer " + token}
    admin = keycloak + "/admin/realms/omb"
    found = requests.get(admin + "/clients", params={"clientId": CLIENT_ID}, headers=h, timeout=30).json()
    if not found:
        body = {"clientId": CLIENT_ID, "secret": CLIENT_SECRET, "publicClient": False,
                "serviceAccountsEnabled": True, "standardFlowEnabled": False, "directAccessGrantsEnabled": False,
                "protocolMappers": [
                    {"name": "realm roles", "protocol": "openid-connect",
                     "protocolMapper": "oidc-usermodel-realm-role-mapper",
                     "config": {"claim.name": "roles", "multivalued": "true", "access.token.claim": "true",
                                "jsonType.label": "String"}},
                    {"name": "audience omb-api", "protocol": "openid-connect",
                     "protocolMapper": "oidc-audience-mapper",
                     "config": {"included.custom.audience": "omb-api", "access.token.claim": "true"}}]}
        requests.post(admin + "/clients", json=body, headers=h, timeout=30).raise_for_status()
        found = requests.get(admin + "/clients", params={"clientId": CLIENT_ID}, headers=h, timeout=30).json()
    client = found[0]["id"]
    user = requests.get(admin + "/clients/%s/service-account-user" % client, headers=h, timeout=30).json()["id"]
    role = requests.get(admin + "/roles/omb-admin", headers=h, timeout=30).json()
    requests.post(admin + "/users/%s/role-mappings/realm" % user, json=[role], headers=h,
                  timeout=30).raise_for_status()


class Stoppable(threading.Thread):
    def __init__(self, name, log, until):
        super().__init__(name=name, daemon=True)
        self.log, self.until = log, until
        self.rng = random.Random(name)

    def running(self):
        return time.time() < self.until

    def think(self, low=0.5, high=2.0):
        time.sleep(self.rng.uniform(low, high))


class UiUser(Stoppable):
    def __init__(self, name, role, base, log, until):
        super().__init__(name, log, until)
        self.role, self.base = role, base
        self.s = requests.Session()
        self.s.auth = USERS[role]

    def run(self):
        while self.running():
            if self.role == "viewer":
                timed(self.log, self.role, "GET /", lambda: self.s.get(self.base + "/", timeout=30))
                for _ in range(3):  # the overview refreshes itself in the background
                    timed(self.log, self.role, "GET /fragments/overview",
                          lambda: self.s.get(self.base + "/fragments/overview", headers={"HX-Request": "true"},
                                             timeout=30))
                    self.think()
            elif self.role == "operator":
                route = self.rng.choice(ROUTES)
                timed(self.log, self.role, "GET /routes/*/dead-letters",
                      lambda: self.s.get(self.base + "/routes/%s/dead-letters" % route, timeout=30))
            else:
                timed(self.log, self.role, "GET /audit", lambda: self.s.get(self.base + "/audit", timeout=30))
                timed(self.log, self.role, "GET /config", lambda: self.s.get(self.base + "/config", timeout=30))
            self.think()


class TokenClient(Stoppable):
    def __init__(self, name, base, keycloak, log, until):
        super().__init__(name, log, until)
        self.base, self.keycloak = base, keycloak
        self.s = requests.Session()
        self.token, self.expires = None, 0

    def bearer(self):
        if time.time() > self.expires - 30:
            response = timed(self.log, "token", "POST keycloak token", lambda: requests.post(
                self.keycloak + "/realms/omb/protocol/openid-connect/token",
                data={"grant_type": "client_credentials", "client_id": CLIENT_ID, "client_secret": CLIENT_SECRET},
                timeout=30), ok=(200,))
            if response is None:
                return None
            body = response.json()
            self.token, self.expires = body["access_token"], time.time() + body["expires_in"]
        return {"Authorization": "Bearer " + self.token}

    def run(self):
        while self.running():
            h = self.bearer()
            if h is None:
                self.think(2, 5)
                continue
            config = timed(self.log, "token", "GET /api/config",
                           lambda: self.s.get(self.base + "/api/config?format=json", headers=h, timeout=30), ok=(200,))
            timed(self.log, "token", "GET /api/config/versions",
                  lambda: self.s.get(self.base + "/api/config/versions", headers=h, timeout=30), ok=(200,))
            if config is not None:
                timed(self.log, "token", "POST /api/config/validate",
                      lambda: self.s.post(self.base + "/api/config/validate?format=json", data=config.text,
                                          headers=dict(h, **{"Content-Type": "application/json"}), timeout=30),
                      ok=(200,))
            self.think(0.5, 1.5)


class Applier(Stoppable):
    """Changes the redelivery max-delay of one route per step (10 s <-> 11 s), round robin."""

    def __init__(self, base, log, until, every):
        super().__init__("applier", log, until)
        self.base, self.every = base, every
        self.s = requests.Session()
        self.s.auth = USERS["admin"]
        self.applied = 0

    def run(self):
        i = 0
        time.sleep(self.every)
        while self.running():
            response = timed(self.log, "admin", "GET /api/config",
                             lambda: self.s.get(self.base + "/api/config?format=json", timeout=30), ok=(200,))
            if response is not None:
                config = response.json()
                routes = config.get("omb", config)["routes"]
                route = routes[i % len(routes)]
                redelivery = route.setdefault("redelivery", {})
                redelivery["max-delay"] = "11s" if redelivery.get("max-delay") != "11s" else "10s"
                result = timed(self.log, "admin", "PUT /api/config", lambda: self.s.put(
                    self.base + "/api/config?format=json&comment=load+test+change+%d" % i, data=json.dumps(config),
                    headers={"Content-Type": "application/json"}, timeout=120), ok=(200,))
                self.log.event("config-apply", "%s max-delay %s: %s" % (
                    route["id"], redelivery["max-delay"], result.text[:200] if result is not None else "FAILED"))
                self.applied += result is not None
                i += 1
            time.sleep(self.every)


class DeadLetterScenario(Stoppable):
    ROUTE = "DPCU1-smb-to-ibm"

    def __init__(self, base, log, until, start_after, outage):
        super().__init__("dlq", log, until)
        self.base, self.start_after, self.outage = base, start_after, outage
        self.s = requests.Session()
        self.s.auth = USERS["operator"]
        self.resent = []
        self.failed = 0

    def mqsc(self, command):
        return subprocess.run(COMPOSE + ["exec", "-T", "ibmmq", "runmqsc", "QM1"], cwd=REPO, input=command + "\n",
                              capture_output=True, text=True, timeout=60).stdout

    def run(self):
        time.sleep(self.start_after)
        self.log.event("dlq-outage-begin", "ibm_to_DPCU1 PUT(DISABLED) for %d s" % self.outage)
        self.mqsc("ALTER QLOCAL('ibm_to_DPCU1') PUT(DISABLED)")
        time.sleep(self.outage)
        self.mqsc("ALTER QLOCAL('ibm_to_DPCU1') PUT(ENABLED)")
        self.log.event("dlq-outage-end")
        time.sleep(20)  # messages still in their retries reach the dead-letter queue
        idle_rounds = 0
        while idle_rounds < 3:
            page = timed(self.log, "operator", "GET /routes/*/dead-letters",
                         lambda: self.s.get(self.base + "/routes/%s/dead-letters" % self.ROUTE, timeout=60))
            ids = re.findall(r'/routes/%s/dead-letters/resend\?id=([^&"]+)"' % re.escape(self.ROUTE), page.text) if page else []
            if not ids:
                idle_rounds += 1
                time.sleep(5)
                continue
            idle_rounds = 0
            for dead_letter in ids:
                response = timed(self.log, "operator", "POST /routes/*/dead-letters/resend", lambda: self.s.post(
                    self.base + "/routes/%s/dead-letters/resend?id=%s" % (self.ROUTE, dead_letter),
                    allow_redirects=False, timeout=60), ok=(302,))
                if response is not None and "error" not in response.headers.get("Location", ""):
                    self.resent.append(dead_letter)
                else:
                    self.failed += 1
        self.log.event("dlq-resend-done", "%d resent, %d failed" % (len(self.resent), self.failed))


def summarise(log, out, extra):
    by = {}
    for _, client, label, status, ms in log.rows:
        item = by.setdefault("%s %s" % (client, label), {"count": 0, "errors": {}, "ms": []})
        item["count"] += 1
        item["ms"].append(ms)
        if not (isinstance(status, int) and status < 400):
            item["errors"][str(status)] = item["errors"].get(str(status), 0) + 1
    duration = max(1.0, (log.rows[-1][0] - log.rows[0][0]) / 1e9) if log.rows else 1.0
    summary = {"duration_s": round(duration), "requests": len(log.rows),
               "requests_per_s": round(len(log.rows) / duration, 1),
               "errors": sum(sum(v["errors"].values()) for v in by.values()), "endpoints": {}}
    for key, item in sorted(by.items()):
        summary["endpoints"][key] = {"count": item["count"], "errors": item["errors"],
                                     "p50_ms": checker.percentile(item["ms"], 50),
                                     "p95_ms": checker.percentile(item["ms"], 95),
                                     "p99_ms": checker.percentile(item["ms"], 99), "max_ms": max(item["ms"])}
    summary.update(extra)
    with open(os.path.join(out, "summary-api.json"), "w") as f:
        json.dump(summary, f, indent=2)
    lines = ["# API and web UI load: %d requests in %d s (%.1f per second), %d errors" % (
        summary["requests"], summary["duration_s"], summary["requests_per_s"], summary["errors"]), "",
        "| Client and request | Count | Errors | p50 | p95 | p99 | max |", "|---|---|---|---|---|---|---|"]
    for key, e in summary["endpoints"].items():
        lines.append("| %s | %d | %s | %.0f ms | %.0f ms | %.0f ms | %.0f ms |" % (
            key, e["count"], ", ".join("%s: %d" % kv for kv in e["errors"].items()) or "0",
            e["p50_ms"], e["p95_ms"], e["p99_ms"], e["max_ms"]))
    lines += ["", "Configuration changes applied: %d. Dead letters resent: %d (failed: %d)." % (
        extra["config_changes_applied"], extra["dead_letters_resent"], extra["dead_letter_resends_failed"]), ""]
    with open(os.path.join(out, "report-api.md"), "w") as f:
        f.write("\n".join(lines))
    print("\n".join(lines))
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--duration", type=float, default=900, help="seconds (default 900)")
    parser.add_argument("--base", default="http://localhost:8080")
    parser.add_argument("--keycloak", default="http://localhost:8180")
    parser.add_argument("--ui-users", type=int, default=20, help="parallel web UI users (default 20)")
    parser.add_argument("--token-clients", type=int, default=5, help="parallel bearer-token clients (default 5)")
    parser.add_argument("--apply-every", type=float, default=60, help="seconds between config changes, 0 = none")
    parser.add_argument("--dlq-after", type=float, default=120, help="start of the dead-letter scenario, -1 = none")
    parser.add_argument("--dlq-outage", type=float, default=30, help="seconds IBM MQ refuses puts (default 30)")
    parser.add_argument("--out", required=True, help="result folder")
    args = parser.parse_args()
    os.makedirs(args.out, exist_ok=True)
    log = Log(args.out)
    if args.token_clients:
        keycloak_client(args.keycloak)
        log.event("keycloak-client", CLIENT_ID)
    until = time.time() + args.duration
    threads = []
    for i in range(args.ui_users):
        role = "viewer" if i % 20 < 12 else ("operator" if i % 20 < 17 else "admin")
        threads.append(UiUser("ui-%d" % i, role, args.base, log, until))
    for i in range(args.token_clients):
        threads.append(TokenClient("token-%d" % i, args.base, args.keycloak, log, until))
    applier = Applier(args.base, log, until, args.apply_every) if args.apply_every > 0 else None
    dlq = DeadLetterScenario(args.base, log, until + 600, args.dlq_after, args.dlq_outage) if args.dlq_after >= 0 else None
    threads += [t for t in (applier, dlq) if t]
    log.event("api-load-begin", "%d UI users, %d token clients" % (args.ui_users, args.token_clients))
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    log.event("api-load-end")
    summary = summarise(log, args.out, {
        "config_changes_applied": applier.applied if applier else 0,
        "dead_letters_resent": len(dlq.resent) if dlq else 0,
        "dead_letter_resends_failed": dlq.failed if dlq else 0})
    log.close()
    return 0 if summary["errors"] == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
