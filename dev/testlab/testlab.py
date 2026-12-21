#!/usr/bin/env python3
"""Test scenario installer of Open Message Bridge (see docs/testing/testlab.md).

Installs a test scenario on two hosts: the bridge host (a VM with the role omb_rhel) and the
broker host (Docker with IBM MQ, RabbitMQ, the Service Bus emulator and Samba). A profile names the
two hosts. The installer remembers the installed version and scenario on the bridge host. When the
version or the scenario changes, it removes the old installation, cleans the brokers and installs
again.

Commands:
  list                         show the scenarios
  status                       show the installed version and scenario, and an active load test
  install <scenario>           install a scenario (default version: the newest release)
  upgrade                      install the installed scenario again with the newest release
  run <scenario> [<mode>]      start the test of the installed scenario
  cleanup                      empty the shares and queues and reset the database of the bridge
  uninstall                    remove the bridge and the brokers

Needs: Python 3.9 or later with PyYAML, git, ssh and ansible-playbook on this computer.
"""
import argparse
import getpass
import json
import os
import re
import shlex
import subprocess
import sys
import tempfile

import yaml

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
HERE = os.path.join(REPO, "dev", "testlab")
STATE_FILE = "/var/lib/omb-testlab/state.json"
# The copy of the release for the scenario rhel-cis on the bridge host.
RELEASE_ON_BRIDGE = "/var/lib/omb-testlab/release"
SEMVER = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
SSH = ["ssh", "-o", "BatchMode=yes"]
PROFILE_KEYS = {"bridge", "brokers", "ansible-vars"}
BRIDGE_KEYS = {"ssh", "container", "address", "become", "ssh-from-brokers"}
BROKER_KEYS = {"host", "ssh", "address", "dir"}
# Lists the load tests on the broker host. The brackets keep grep from finding itself. pgrep -a of
# macOS does not show the command.
ACTIVE_RUNS = "ps ax -o pid= -o command= | grep -E '[l]oadtest[.]py' | sed 's/^ *//' || true"


class ConfigError(Exception):
    """A wrong profile, scenario or version, or a state that does not permit the command."""


class CommandError(Exception):
    """A command on this computer, the bridge host or the broker host failed."""

    def __init__(self, cmd, result):
        self.cmd, self.result = cmd, result
        detail = ((result.stderr or "") + (result.stdout or "")).strip()[-600:]
        super().__init__("command failed with exit code %s: %s%s" % (
            result.returncode, " ".join(cmd)[:300], "\n" + detail if detail else ""))


class Runner:
    """Runs commands on this computer."""

    def run(self, cmd, cwd=None, input=None, check=True, capture=True, env=None):
        result = subprocess.run(cmd, cwd=cwd, input=input, text=True, env=env,
                                capture_output=capture)
        if check and result.returncode != 0:
            raise CommandError(cmd, result)
        return result


# Profiles ---------------------------------------------------------------------------------------

class Profile:
    """The bridge host and the broker host of one test setup."""

    def __init__(self, name, data):
        if not isinstance(data, dict):
            raise ConfigError("profile %s: the file must contain a mapping" % name)
        unknown(data, PROFILE_KEYS, "profile")
        bridge = data.get("bridge") or {}
        brokers = data.get("brokers") or {}
        unknown(bridge, BRIDGE_KEYS, "bridge")
        unknown(brokers, BROKER_KEYS, "brokers")
        self.name = name
        self.bridge_ssh = bridge.get("ssh")
        self.bridge_container = bridge.get("container")
        if not self.bridge_ssh and not self.bridge_container:
            raise ConfigError("bridge: set ssh or container")
        if self.bridge_ssh and self.bridge_container:
            raise ConfigError("bridge: set ssh or container, not both")
        self.bridge_address = bridge.get("address")
        if self.bridge_ssh and not self.bridge_address:
            raise ConfigError("bridge: address is missing (the address of the bridge host for the broker host)")
        self.become = bridge.get("become", "ask" if self.bridge_ssh else "none")
        if self.become not in ("ask", "none"):
            raise ConfigError("bridge: become must be ask or none")
        self.bridge_ssh_from_brokers = bridge.get("ssh-from-brokers") or self.bridge_address
        if brokers.get("host") == "local" and not brokers.get("ssh"):
            self.brokers_ssh = None
        elif brokers.get("ssh") and not brokers.get("host"):
            self.brokers_ssh = brokers["ssh"]
        else:
            raise ConfigError("brokers: set host: local or ssh: <SSH name of the broker host>")
        self.brokers_address = brokers.get("address")
        if not self.brokers_address:
            raise ConfigError("brokers: address is missing (the address of the broker host for the bridge host)")
        self.brokers_dir = brokers.get("dir", "omb-testlab")
        self.ansible_vars = data.get("ansible-vars") or {}


def unknown(data, allowed, where):
    if not isinstance(data, dict):
        raise ConfigError("%s: must be a mapping" % where)
    for key in sorted(set(data) - allowed):
        raise ConfigError("%s: unknown key %s (allowed: %s)" % (where, key, ", ".join(sorted(allowed))))


def load_profile(path):
    with open(path) as f:
        data = yaml.safe_load(f)
    name = os.path.splitext(os.path.basename(path))[0]
    return Profile(name, data)


def find_profile(name, home=None):
    """A path, or a name in ~/.omb-testlab/ or in dev/testlab/profiles/ (in this order)."""
    if os.sep in name or name.endswith(".yml"):
        if os.path.exists(name):
            return name
        raise ConfigError("no profile file %s" % name)
    home = home or os.path.expanduser("~")
    for folder in (os.path.join(home, ".omb-testlab"), os.path.join(HERE, "profiles")):
        path = os.path.join(folder, name + ".yml")
        if os.path.exists(path):
            return path
    raise ConfigError("no profile %s in ~/.omb-testlab/ or dev/testlab/profiles/" % name)


# Scenarios --------------------------------------------------------------------------------------

class Scenario:
    """A test scenario: what it installs and how its test runs (dev/testlab/scenarios/<name>.yml)."""

    def __init__(self, name, data):
        self.name = name
        self.description = data["description"].strip()
        self.bridge_vars = data["bridge-vars"]
        self.minimum_version = data["minimum-version"]
        self.netfault = bool(data.get("netfault", False))
        # False: the scenario needs no brokers (the VM test of the role brings its own broker).
        self.brokers = bool(data.get("brokers", True))
        self.keycloak = bool(data.get("keycloak", False))
        # Settings that the installer adds to omb_config of bridge-vars.
        self.config_extra = data.get("config-extra")
        self.run = data["run"]
        # A load test with a bridge in a VM uses sudo for systemctl and journalctl, and needs a correct clock.
        self.sudo_rule = self.run["type"] == "loadtest"


def scenario_names():
    folder = os.path.join(HERE, "scenarios")
    return sorted(f[:-4] for f in os.listdir(folder) if f.endswith(".yml"))


def load_scenario(name):
    if name not in scenario_names():
        raise ConfigError("no scenario %s (scenarios: %s)" % (name, ", ".join(scenario_names())))
    with open(os.path.join(HERE, "scenarios", name + ".yml")) as f:
        return Scenario(name, yaml.safe_load(f))


def list_scenarios():
    return [load_scenario(name) for name in scenario_names()]


# Versions and state -----------------------------------------------------------------------------

def version_key(version):
    return tuple(int(part) for part in SEMVER.match(version).groups())


def choose_version(requested, tags, minimum):
    """The requested release, or the newest release when none is requested."""
    released = sorted((t for t in tags if SEMVER.match(t)), key=version_key)
    if requested is None:
        if not released:
            raise ConfigError("no release tags found (run: git fetch --tags)")
        version = released[-1]
    elif not SEMVER.match(requested):
        raise ConfigError("%s is not a version (use for example 0.3.9)" % requested)
    elif requested not in released:
        raise ConfigError("no release %s (git tag missing; newest: %s)" % (requested, released[-1] if released else "none"))
    else:
        version = requested
    if version_key(version) < version_key(minimum):
        raise ConfigError("version %s is too old: the scenario needs %s or later" % (version, minimum))
    return version


def merge(base, extra):
    """base with the keys of extra; mappings are merged, other values replaced."""
    result = dict(base)
    for key, value in extra.items():
        if isinstance(value, dict) and isinstance(result.get(key), dict):
            result[key] = merge(result[key], value)
        else:
            result[key] = value
    return result


def install_plan(state, version, scenario, profile, reinstall):
    """("keep", reason) when the installation matches, otherwise ("reinstall", reason)."""
    if not state:
        return "reinstall", "no installation of the test lab on the bridge host (old files are removed first)"
    changes = ["%s %s -> %s" % (key, state.get(key), wanted)
               for key, wanted in (("version", version), ("scenario", scenario), ("profile", profile))
               if state.get(key) != wanted]
    if reinstall:
        changes.append("--reinstall")
    if changes:
        return "reinstall", ", ".join(changes)
    return "keep", "version %s and scenario %s are installed" % (version, scenario)


# The test lab -----------------------------------------------------------------------------------

class Lab:
    """The commands of the installer for one profile."""

    def __init__(self, profile, runner, work=None, tags=None, ask_password=None, say=print):
        self.profile = profile
        self.runner = runner
        self.work = work or os.path.join(REPO, "target", "testlab", profile.name)
        os.makedirs(self.work, exist_ok=True)
        self.tags = tags
        self.ask_password = ask_password or (lambda: getpass.getpass("sudo password on the bridge host: "))
        self.say = say
        self.password = None
        self.synced = False

    # Broker host

    def brokers(self, *args, check=True, capture=True):
        """Runs dev/testlab/brokers.sh on the broker host."""
        command = "bash dev/testlab/brokers.sh " + " ".join(shlex.quote(a) for a in args)
        if self.profile.brokers_ssh:
            self.sync()
            cmd = SSH + [self.profile.brokers_ssh, "cd %s && %s" % (shlex.quote(self.profile.brokers_dir), command)]
            return self.runner.run(cmd, check=check, capture=capture)
        return self.runner.run(["bash", "-c", command], cwd=REPO, check=check, capture=capture)

    def sync(self):
        """Copies the files of this checkout to the broker host (only for a broker host over SSH)."""
        if self.synced or not self.profile.brokers_ssh:
            return
        target = shlex.quote(self.profile.brokers_dir)
        remote = "mkdir -p %s && tar -xzf - -C %s" % (target, target)
        self.runner.run(["bash", "-c", "git ls-files -z -co --exclude-standard | tar --null -T - -czf - | %s %s %s" % (
            " ".join(SSH), shlex.quote(self.profile.brokers_ssh), shlex.quote(remote))], cwd=REPO)
        self.synced = True

    def active_runs(self):
        """The load tests on the broker host. It reads only the process list and changes no file."""
        if self.profile.brokers_ssh:
            cmd = SSH + [self.profile.brokers_ssh, ACTIVE_RUNS]
        else:
            cmd = ["bash", "-c", ACTIVE_RUNS]
        return self.runner.run(cmd).stdout.strip()

    def refuse_during_run(self, force):
        if force:
            return
        active = self.active_runs()
        if active:
            raise ConfigError("a load test runs on the broker host:\n%s\nWait until it ends, or add --force." % active)

    # Bridge host

    def state(self):
        if self.profile.bridge_ssh:
            cmd = SSH + [self.profile.bridge_ssh, "cat", STATE_FILE]
        else:
            cmd = ["docker", "exec", self.profile.bridge_container, "cat", STATE_FILE]
        result = self.runner.run(cmd, check=False)
        if result.returncode != 0:
            # Only a missing file means "nothing installed". A failed connection must not start a reinstall.
            if "No such file" in (result.stderr or ""):
                return None
            raise ConfigError("cannot read the state of the bridge host: %s" % (result.stderr or result.stdout).strip())
        if not result.stdout.strip():
            return None
        try:
            return json.loads(result.stdout)
        except ValueError:
            return None

    def bridge_address(self):
        if self.profile.bridge_address:
            return self.profile.bridge_address
        result = self.runner.run(["docker", "inspect", "--format",
                                  "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                                  self.profile.bridge_container])
        return result.stdout.strip()

    def inventory(self):
        if self.profile.bridge_ssh:
            host = {"ansible_host": self.profile.bridge_ssh}
        else:
            host = {"ansible_host": self.profile.bridge_container,
                    "ansible_connection": "community.docker.docker"}
        host["ansible_python_interpreter"] = "/usr/bin/python3"
        path = os.path.join(self.work, "inventory.yml")
        with open(path, "w") as f:
            yaml.safe_dump({"omb": {"hosts": {"bridge": host}}}, f)
        return path

    def prepare_release(self, version):
        """Extracts the Ansible collection and the test variables of a release tag."""
        folder = os.path.join(REPO, "target", "testlab", "releases", version)
        done = os.path.join(folder, ".complete")
        if not os.path.exists(done):
            os.makedirs(folder, exist_ok=True)
            self.runner.run(["bash", "-c", "git archive %s deploy/ansible dev/netfault/omb-vm-vars.yml | tar -x -C %s"
                             % (shlex.quote("refs/tags/" + version), shlex.quote(folder))], cwd=REPO)
            collection = os.path.join(folder, "collections", "ansible_collections", "tokitaari")
            os.makedirs(collection, exist_ok=True)
            link = os.path.join(collection, "omb")
            if not os.path.lexists(link):
                os.symlink(os.path.join(folder, "deploy", "ansible"), link)
            open(done, "w").close()
        return folder

    def release_archive(self, version):
        """A tar.gz file of the complete release tag, for the scenario rhel-cis."""
        path = os.path.join(REPO, "target", "testlab", "releases", "omb-%s.tar.gz" % version)
        if not os.path.exists(path):
            os.makedirs(os.path.dirname(path), exist_ok=True)
            self.runner.run(["git", "archive", "--format=tar.gz", "-o", path, "refs/tags/" + version], cwd=REPO)
        return path

    def ansible(self, action, version, scenario=None, old_version=None, state=None, purge=False, archive=""):
        """Runs dev/testlab/bridge.yml with one action on the bridge host."""
        release = self.prepare_release(version)
        values = {
            "testlab_action": action,
            "testlab_version": version,
            "testlab_old_version": old_version or "",
            "testlab_scenario": scenario.name if scenario else (state or {}).get("scenario", ""),
            "testlab_profile": self.profile.name,
            "testlab_netfault": bool(scenario and scenario.netfault),
            "testlab_sudo_rule": bool(scenario and scenario.sudo_rule),
            "testlab_release_archive": archive,
            "testlab_netfault_helper": os.path.join(REPO, "dev", "netfault", "omb-netfault.sh"),
            "testlab_broker_address": self.profile.brokers_address,
            "testlab_commit": self.commit(),
            "testlab_purge": purge,
            "omb_version": version,
            "omb_netfault_broker_host": self.profile.brokers_address,
        }
        bridge_vars = (scenario.bridge_vars if scenario else "dev/netfault/omb-vm-vars.yml")
        if scenario and scenario.config_extra:
            with open(os.path.join(release, bridge_vars)) as f:
                config = yaml.safe_load(yaml.safe_load(f)["omb_config"])
            values["omb_config"] = yaml.safe_dump(merge(config, scenario.config_extra), sort_keys=False,
                                                  default_flow_style=False, width=200)
        values.update(self.profile.ansible_vars)
        vars_file = os.path.join(self.work, "testlab-vars.json")
        with open(vars_file, "w") as f:
            json.dump(values, f, indent=2)
        cmd = ["ansible-playbook", "-i", self.inventory(), os.path.join(HERE, "bridge.yml"),
               "-e", "@" + os.path.join(release, bridge_vars), "-e", "@" + vars_file]
        env = dict(os.environ, ANSIBLE_COLLECTIONS_PATH=os.path.join(release, "collections"),
                   ANSIBLE_NOCOLOR="1", ANSIBLE_DISPLAY_SKIPPED_HOSTS="false")
        password_file = None
        try:
            if self.profile.become == "ask":
                if self.password is None:
                    self.password = self.ask_password()
                fd, password_file = tempfile.mkstemp(prefix="become-", dir=self.work)
                with os.fdopen(fd, "w") as f:
                    f.write(self.password)
                cmd += ["--become-password-file", password_file]
            if action == "uninstall":
                self.say("== bridge host: uninstall (installed version: %s)" % (old_version or "unknown"))
            else:
                self.say("== bridge host: %s (version %s)" % (action, version))
            self.runner.run(cmd, cwd=REPO, env=env, capture=False)
        finally:
            if password_file:
                os.remove(password_file)

    def commit(self):
        try:
            return self.runner.run(["git", "rev-parse", "--short", "HEAD"], cwd=REPO, check=False).stdout.strip()
        except OSError:
            return ""

    def release_tags(self):
        if self.tags is None:
            self.runner.run(["git", "fetch", "--tags", "--quiet", "origin"], cwd=REPO, check=False)
            self.tags = self.runner.run(["git", "tag"], cwd=REPO).stdout.split()
        return self.tags

    # Commands

    def install(self, scenario_name, version, reinstall=False, force=False):
        scenario = load_scenario(scenario_name)
        version = choose_version(version, self.release_tags(), scenario.minimum_version)
        self.refuse_during_run(force)
        self.sync()
        state = self.state()
        plan, reason = install_plan(state, version, scenario.name, self.profile.name, reinstall)
        self.say("== %s: %s" % ("keep" if plan == "keep" else "reinstall", reason))
        if not scenario.brokers:
            if plan != "keep":
                self.ansible("uninstall", version, scenario, old_version=(state or {}).get("version"))
                self.ansible("rhel-prepare", version, scenario, archive=self.release_archive(version))
            self.say("== installed: scenario %s, version %s. Start the test with: run %s"
                     % (scenario.name, version, scenario.name))
            return
        up = ["up", "--keycloak"] if scenario.keycloak else ["up"]
        if plan == "keep":
            self.step_brokers(*up)
            self.ansible("start", version, scenario)
        else:
            self.ansible("uninstall", version, scenario, old_version=(state or {}).get("version"))
            self.step_brokers(*up)
            self.step_brokers("clean")
            self.ansible("install", version, scenario)
        self.step_brokers("verify")
        self.say("== installed: scenario %s, version %s, profile %s" % (scenario.name, version, self.profile.name))

    def upgrade(self, force=False):
        state = self.installed()
        self.install(state["scenario"], None, force=force)

    def cleanup(self, force=False):
        self.refuse_during_run(force)
        self.sync()
        state = self.installed()
        version = state["version"]
        scenario = load_scenario(state["scenario"])
        if not scenario.brokers:
            raise ConfigError("scenario %s has nothing to clean. Install another scenario, or run uninstall" % scenario.name)
        self.ansible("stop", version, scenario)
        self.step_brokers("clean")
        self.step_brokers(*(["up", "--keycloak"] if scenario.keycloak else ["up"]))
        self.ansible("reset", version, scenario)
        self.step_brokers("verify")
        self.say("== clean: empty shares and queues, new database, bridge %s ready" % version)

    def uninstall(self, force=False, bridge_only=False):
        self.refuse_during_run(force)
        self.sync()
        state = self.state() or {}
        old = state.get("version")
        version = old if old and old in self.release_tags() else choose_version(None, self.release_tags(), "0.0.0")
        self.ansible("uninstall", version, old_version=old, state=state, purge=True)
        if not bridge_only:
            self.step_brokers("down")
        self.say("== removed" + (" (the brokers stay)" if bridge_only else ""))

    def run(self, scenario_name, mode, force=False):
        scenario = load_scenario(scenario_name)
        self.refuse_during_run(force)
        self.sync()
        state = self.installed()
        if state.get("scenario") != scenario.name:
            raise ConfigError("scenario %s is installed. First run: install %s" % (state.get("scenario"), scenario.name))
        if scenario.run["type"] == "verify":
            self.step_brokers("verify")
            return
        if scenario.run["type"] == "rhel-vm-test":
            self.rhel_vm_test(state)
            return
        modes = scenario.run["modes"]
        mode = mode or scenario.run["default"]
        if mode not in modes:
            raise ConfigError("no mode %s (modes: %s)" % (mode, ", ".join(sorted(modes))))
        settings = modes[mode]
        args = ["run"]
        if self.profile.brokers_ssh:
            args.append("--background")
        args += ["--name", settings["name"], "--duration", settings["duration"]]
        args += [str(a) for a in settings.get("load-args", [])]
        if self.profile.bridge_container:
            args += ["--fault-cmd", "docker exec %s" % self.profile.bridge_container]
        else:
            args += ["--vm", self.profile.bridge_ssh_from_brokers if self.profile.brokers_ssh else self.profile.bridge_ssh]
        args += ["--bridge-url", "http://%s:8081" % self.bridge_address()]
        if settings.get("failures"):
            args += ["--failures", settings["failures"]]
        if settings.get("plan"):
            args += ["--plan"] + [str(a) for a in settings["plan"]]
        if settings.get("api-args"):
            args += ["--api", "--base", "http://%s:8080" % self.bridge_address(),
                     "--keycloak", "http://%s:8180" % self.profile.brokers_address]
            args += [str(a) for a in settings["api-args"]]
        self.say("== broker host: %s run of %s (%s)" % (mode, scenario.name, settings["duration"]))
        self.brokers(*args, capture=False)
        if self.profile.brokers_ssh:
            self.say("== the run continues on the broker host. See it with: status")

    def rhel_vm_test(self, state):
        """Runs e2e/rhel-vm-test.sh of the release on the bridge host and copies the results here."""
        script = RELEASE_ON_BRIDGE + "/e2e/rhel-vm-test.sh"
        if self.profile.bridge_ssh:
            # -t: sudo asks for the password in this terminal.
            prefix = ["ssh", "-t", self.profile.bridge_ssh, "sudo"]
            fetch = SSH + [self.profile.bridge_ssh]
        else:
            prefix = ["docker", "exec", self.profile.bridge_container]
            fetch = ["docker", "exec", self.profile.bridge_container]
        self.say("== bridge host: VM test of the role, version %s (takes 10 to 30 minutes)" % state["version"])
        result = self.runner.run(prefix + [script], check=False, capture=False)
        target = os.path.join(self.work, "rhel-cis-%s" % state["version"])
        os.makedirs(target, exist_ok=True)
        copy = " ".join(shlex.quote(a) for a in fetch + ["tar", "-C", RELEASE_ON_BRIDGE, "-czf", "-",
                                                         "--ignore-failed-read", "e2e-cis.log", "cis-results"])
        self.runner.run(["bash", "-c", "%s | tar -xzf - -C %s" % (copy, shlex.quote(target))], check=False)
        self.say("== results: %s" % target)
        if result.returncode != 0:
            raise CommandError(prefix + [script], result)

    def status(self):
        state = self.state()
        if state:
            self.say("installed: scenario %s, version %s, profile %s (%s)" % (
                state.get("scenario"), state.get("version"), state.get("profile"), state.get("installed", "")))
        else:
            self.say("installed: nothing (no %s on the bridge host)" % STATE_FILE)
        active = self.active_runs()
        self.say("load test: " + ("running\n" + active if active else "none"))

    def installed(self):
        state = self.state()
        if not state:
            raise ConfigError("nothing is installed on the bridge host. First run: install <scenario>")
        return state

    def step_brokers(self, *command):
        self.say("== broker host: %s" % " ".join(command))
        self.brokers(*command, capture=False)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--profile", default=os.environ.get("OMB_TESTLAB_PROFILE", "default"),
                        help="profile name or file (default: default, or OMB_TESTLAB_PROFILE)")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("list", help="show the scenarios")
    sub.add_parser("status", help="show the installation and an active load test")
    p = sub.add_parser("install", help="install a scenario")
    p.add_argument("scenario")
    p.add_argument("--version", help="release to install (default: the newest release)")
    p.add_argument("--reinstall", action="store_true", help="remove and install also when nothing changed")
    p.add_argument("--force", action="store_true", help="also during a load test")
    p = sub.add_parser("upgrade", help="install the installed scenario with the newest release")
    p.add_argument("--force", action="store_true")
    p = sub.add_parser("run", help="start the test of the installed scenario")
    p.add_argument("scenario")
    p.add_argument("mode", nargs="?", help="for network-fault: check (20 minutes, default) or full (12 hours)")
    p.add_argument("--force", action="store_true")
    p = sub.add_parser("cleanup", help="empty shares and queues, reset the database")
    p.add_argument("--force", action="store_true")
    p = sub.add_parser("uninstall", help="remove the bridge and the brokers")
    p.add_argument("--bridge-only", action="store_true", help="keep the brokers")
    p.add_argument("--force", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.command == "list":
            for s in list_scenarios():
                print("%-15s %s" % (s.name, s.description))
            return 0
        lab = Lab(load_profile(find_profile(args.profile)), Runner())
        if args.command == "status":
            lab.status()
        elif args.command == "install":
            lab.install(args.scenario, args.version, args.reinstall, args.force)
        elif args.command == "upgrade":
            lab.upgrade(args.force)
        elif args.command == "run":
            lab.run(args.scenario, args.mode, args.force)
        elif args.command == "cleanup":
            lab.cleanup(args.force)
        elif args.command == "uninstall":
            lab.uninstall(args.force, args.bridge_only)
    except (ConfigError, CommandError) as error:
        print("ERROR: %s" % error, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("stopped", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
