#!/usr/bin/env python3
"""Installer of Open Message Bridge for RHEL 9, Rocky Linux 9 and AlmaLinux 9.

Run it on the bridge host with sudo, or on an admin computer with --host. Over SSH, the installer
copies itself to the bridge host and runs there. The Ansible role omb_rhel does the installation.
Guide: docs/installation-guide.md, "Install on Linux with the installer".

Commands:
  check      examine the host and the connections of an answer file, change nothing
  install    ask the questions (or read --answers), show the changes, then install
  status     show the installed version, the services, the health and the last database dump

Needs only Python 3.9 or later. On the bridge host, it installs Podman and ansible-core with dnf.
"""
import argparse
import configparser
import contextlib
import fcntl
import getpass
import glob
import hashlib
import json
import os
import platform
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PACKAGES = ["podman", "container-selinux", "ansible-core"]
SYSTEMS = {"rhel": "Red Hat Enterprise Linux", "rocky": "Rocky Linux", "almalinux": "AlmaLinux"}
ARCHITECTURES = {"x86_64": "amd64", "aarch64": "arm64"}
ADMIN_HASH = "OMB_ADMIN_PASSWORD_HASH"
# The role writes these variables. A named connection cannot use them.
RESERVED = {"RABBITMQ_PASSWORD", "IBMMQ_PASSWORD", "OMB_DB_PASSWORD", "DB_PASSWORD", ADMIN_HASH}

# The sections and keys of the answer file, with their defaults.
DEFAULTS = {
    "database": {"type": "external", "url": "", "user": "omb", "password-file": ""},
    "rabbitmq": {"enabled": "no", "host": "", "port": "5672", "virtual-host": "/", "user": "omb",
                 "password-file": ""},
    "ibmmq": {"enabled": "no", "connection": "", "queue-manager": "", "channel": "", "user": "",
              "password-file": ""},
    "web": {"port": "8080", "management-port": "8081", "management-address": "127.0.0.1",
            "open-firewall": "yes", "admin-user": "admin", "admin-password-file": ""},
    "images": {"bridge": "", "postgres": ""},
}
HOST = r"[A-Za-z0-9._-]+|\[[0-9A-Fa-f:]+\]"
NAME = r"[A-Za-z0-9._@/-]+"
PORT = r"[0-9]{1,5}"
CHECKED = {
    ("database", "type"): r"external|container",
    ("database", "url"): r"|jdbc:postgresql://[^\s\"'%$\\]+",
    ("database", "user"): NAME,
    ("rabbitmq", "enabled"): r"yes|no",
    ("rabbitmq", "host"): "|" + HOST,
    ("rabbitmq", "port"): PORT,
    ("rabbitmq", "virtual-host"): NAME,
    ("rabbitmq", "user"): NAME,
    ("ibmmq", "enabled"): r"yes|no",
    ("ibmmq", "connection"): r"|[A-Za-z0-9._:-]+\([0-9]{1,5}\)(,[A-Za-z0-9._:-]+\([0-9]{1,5}\))*",
    ("ibmmq", "queue-manager"): r"|[A-Za-z0-9._/]+",
    ("ibmmq", "channel"): r"|[A-Za-z0-9._/]+",
    ("ibmmq", "user"): "|" + NAME,
    ("web", "port"): PORT,
    ("web", "management-port"): PORT,
    ("web", "management-address"): r"[0-9.]+",
    ("web", "open-firewall"): r"yes|no",
    ("web", "admin-user"): r"[A-Za-z0-9._@-]+",
    ("images", "bridge"): r"|[a-z0-9._:/-]+",
    ("images", "postgres"): r"|[a-z0-9._:/-]+",
}


class InstallError(Exception):
    """A wrong answer, a host that is not correct, or a step that failed."""


# Answers ----------------------------------------------------------------------------------------

class Answers:
    """The settings of one installation. Passwords are not part of it."""

    def __init__(self, values=None, variables=None):
        self.values = {section: dict(keys) for section, keys in DEFAULTS.items()}
        for section, keys in (values or {}).items():
            self.values[section].update(keys)
        # Password variables of named connections: name -> file with the password (or empty).
        self.variables = dict(variables or {})

    def get(self, section, key):
        return self.values[section][key]

    def yes(self, section, key):
        return self.values[section][key] == "yes"

    def set(self, section, key, value):
        check_value(section, key, value)
        self.values[section][key] = value

    @classmethod
    def parse(cls, text, where="answer file"):
        parser = configparser.ConfigParser(interpolation=None, delimiters=("=",), default_section="")
        parser.optionxform = str
        try:
            parser.read_string(text)
        except configparser.Error as error:
            raise InstallError("%s: %s" % (where, error))
        answers = cls()
        for section in parser.sections():
            if section == "secrets":
                for name, path in parser[section].items():
                    check_variable(name)
                    answers.variables[name] = path
                continue
            if section not in DEFAULTS:
                raise InstallError("%s: unknown section [%s] (sections: %s, secrets)" % (
                    where, section, ", ".join(DEFAULTS)))
            for key, value in parser[section].items():
                if key not in DEFAULTS[section]:
                    raise InstallError("%s: unknown key %s in [%s] (keys: %s)" % (
                        where, key, section, ", ".join(DEFAULTS[section])))
                answers.set(section, key, value)
        return answers

    def text(self):
        """The answer file without the names of password files."""
        lines = ["# Answers of the last omb-install run. Passwords are not in this file."]
        for section, keys in self.values.items():
            lines += ["", "[%s]" % section]
            lines += ["%s = %s" % (k, v) for k, v in keys.items() if v and not k.endswith("password-file")]
        lines += ["", "[secrets]"] + ["%s =" % name for name in sorted(self.variables)]
        return "\n".join(lines) + "\n"

    def complete(self):
        """Stops when a necessary answer is missing."""
        missing = []
        if self.get("database", "type") == "external" and not self.get("database", "url"):
            missing.append("[database] url")
        if self.yes("rabbitmq", "enabled") and not self.get("rabbitmq", "host"):
            missing.append("[rabbitmq] host")
        if self.yes("ibmmq", "enabled"):
            missing += ["[ibmmq] " + k for k in ("connection", "queue-manager", "channel", "user")
                        if not self.get("ibmmq", k)]
        if missing:
            raise InstallError("missing answers: " + ", ".join(missing))
        if self.get("web", "port") == self.get("web", "management-port"):
            raise InstallError("[web] port and management-port must be different")


def check_value(section, key, value):
    pattern = CHECKED.get((section, key))
    if pattern and not re.fullmatch(pattern, value):
        raise InstallError("[%s] %s: the value '%s' is not correct" % (section, key, value))
    if pattern == PORT and not 1 <= int(value) <= 65535:
        raise InstallError("[%s] %s: a port is a number from 1 to 65535" % (section, key))


def check_variable(name):
    if not re.fullmatch(r"[A-Z][A-Z0-9_]*", name):
        raise InstallError("[secrets] %s: use only capital letters, digits and _" % name)
    if name in RESERVED:
        raise InstallError("[secrets] %s: the installer sets this variable itself" % name)


def check_password(name, value):
    if not value:
        raise InstallError("%s: the password is empty" % name)
    if "\n" in value or "\r" in value or "\0" in value:
        raise InstallError("%s: the password has more than one line" % name)
    if "${" in value:
        raise InstallError("%s: a password with ${ is not possible, because the bridge reads it as a variable" % name)


# Passwords --------------------------------------------------------------------------------------

def password_names(answers):
    """The necessary passwords: variable of the bridge -> (label, password file)."""
    names = {}
    if answers.get("database", "type") == "external":
        names["DB_PASSWORD"] = ("Database password", answers.get("database", "password-file"))
    if answers.yes("rabbitmq", "enabled"):
        names["RABBITMQ_PASSWORD"] = ("RabbitMQ password", answers.get("rabbitmq", "password-file"))
    if answers.yes("ibmmq", "enabled"):
        names["IBMMQ_PASSWORD"] = ("IBM MQ password", answers.get("ibmmq", "password-file"))
    names["ADMIN_PASSWORD"] = ("Password of the web UI user " + answers.get("web", "admin-user"),
                               answers.get("web", "admin-password-file"))
    for name, path in answers.variables.items():
        names[name] = ("Value of " + name, path)
    return names


def given_passwords(answers, folder, environ):
    """The passwords from password files and from the variables OMB_INSTALL_<name>."""
    found = {}
    for name, (label, path) in password_names(answers).items():
        if path:
            path = os.path.join(folder, os.path.expanduser(path))
            try:
                with open(path) as f:
                    value = f.read()
            except (OSError, UnicodeDecodeError) as error:
                raise InstallError("%s: cannot read the password file %s (%s)" % (label, path, error))
            value = value[:-1] if value.endswith("\n") else value
        elif environ.get("OMB_INSTALL_" + name):
            value = environ["OMB_INSTALL_" + name]
        else:
            continue
        check_password(label, value)
        found[name] = value
    return found


def password_hash(password, salt=None):
    """A hash that Spring Security reads: PBKDF2 with SHA-256, 310,000 rounds and a 16-byte salt."""
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 310000, 32)
    return "{pbkdf2@SpringSecurity_v5_8}" + (salt + digest).hex()


def secret_name(variable):
    """The name of the Podman secret that the role omb_rhel uses for a variable."""
    return "omb-" + variable.lower().replace("_", "-")


# The questions ----------------------------------------------------------------------------------

class Terminal:
    """Shows text and asks questions in the terminal."""

    def say(self, text=""):
        print(text, flush=True)

    def interactive(self):
        return sys.stdin.isatty()

    def line(self, prompt):
        try:
            return input(prompt).strip()
        except EOFError:
            raise InstallError("the input ended before the last question")

    def secret(self, prompt):
        return getpass.getpass(prompt)


def ask(terminal, answers, section, key, label):
    """Asks for one answer. An empty line keeps the value in brackets."""
    while True:
        current = answers.get(section, key)
        value = terminal.line("  %s%s: " % (label, " [%s]" % current if current else "")) or current
        try:
            if not value:
                raise InstallError("this answer is necessary")
            answers.set(section, key, value)
            return
        except InstallError as error:
            terminal.say("    %s" % error)


def ask_yes(terminal, label, default):
    while True:
        value = terminal.line("  %s [%s]: " % (label, "Y/n" if default else "y/N")).lower()
        if value in ("", "y", "yes", "n", "no"):
            return default if not value else value.startswith("y")
        terminal.say("    answer y or n")


def ask_questions(terminal, answers, installed):
    """Asks all questions. The current answers are the defaults."""
    terminal.say("\nDatabase")
    if installed:
        terminal.say("  The type of the database stays: " + answers.get("database", "type"))
    else:
        terminal.say("  1) Existing PostgreSQL (recommended for production)")
        terminal.say("  2) PostgreSQL container on this host, with a daily dump")
        default = "2" if answers.get("database", "type") == "container" else "1"
        choice = ""
        while choice not in ("1", "2"):
            choice = terminal.line("  Select [%s]: " % default) or default
        answers.set("database", "type", "external" if choice == "1" else "container")
    if answers.get("database", "type") == "external":
        ask(terminal, answers, "database", "url", "URL (jdbc:postgresql://<host>:5432/<database>)")
        ask(terminal, answers, "database", "user", "User")

    terminal.say("\nMessage systems (you can add more connections later in the web UI)")
    use = ask_yes(terminal, "Use RabbitMQ?", answers.yes("rabbitmq", "enabled"))
    answers.set("rabbitmq", "enabled", "yes" if use else "no")
    if use:
        for key, label in (("host", "Host"), ("port", "Port"), ("virtual-host", "Virtual host"), ("user", "User")):
            ask(terminal, answers, "rabbitmq", key, "  " + label)
    use = ask_yes(terminal, "Use IBM MQ?", answers.yes("ibmmq", "enabled"))
    answers.set("ibmmq", "enabled", "yes" if use else "no")
    if use:
        for key, label in (("connection", "Connection, for example mq01.example.com(1414)"),
                           ("queue-manager", "Queue manager"), ("channel", "Channel"), ("user", "User")):
            ask(terminal, answers, "ibmmq", key, "  " + label)
    terminal.say("  Named connections (SMB, Service Bus and more) read their passwords from variables,")
    terminal.say("  for example OMB_SMB_NAS_PASSWORD. You can add variables later with a new run.")
    while True:
        current = " ".join(sorted(answers.variables))
        names = terminal.line("  Variables, separated by spaces [%s]: " % (current or "none"))
        if not names:
            break
        try:
            names = [] if names == "none" else names.replace(",", " ").split()
            for name in names:
                check_variable(name)
            answers.variables = {name: answers.variables.get(name, "") for name in names}
            break
        except InstallError as error:
            terminal.say("    %s" % error)

    terminal.say("\nWeb UI")
    ask(terminal, answers, "web", "port", "Port")
    ask(terminal, answers, "web", "admin-user", "First administrator")


def ask_passwords(terminal, answers, given, has_current):
    """Asks for the passwords that are not given. An empty answer keeps the current password."""
    passwords = dict(given)
    missing = {n: v for n, v in password_names(answers).items() if n not in passwords}
    if missing:
        terminal.say("\nPasswords (the input is not visible)")
    for name, (label, _) in missing.items():
        keep = has_current(name)
        while True:
            value = terminal.secret("  %s%s: " % (label, " [keep the current one]" if keep else ""))
            if not value and keep:
                break
            try:
                check_password(label, value)
                if terminal.secret("  Type it again: ") != value:
                    raise InstallError("the two inputs are different")
                passwords[name] = value
                break
            except InstallError as error:
                terminal.say("    %s" % error)
    return passwords


# The variables of the role ----------------------------------------------------------------------

def bridge_config(answers):
    """The configuration file of the bridge. The routes are in the database, thus the web UI can change them."""
    return "\n".join([
        "# Written by omb-install. Change it with a new run of omb-install install.",
        "omb:",
        "  config:",
        "    source: database",
        "    seed-file: file:/config/application.yml",
        "  ui:",
        "    users:",
        '      - username: "%s"' % answers.get("web", "admin-user"),
        '        password: "${%s}"' % ADMIN_HASH,
        "        roles: [admin]",
        "  routes: []",
        ""])


def bridge_environment(answers):
    env = {}
    if answers.yes("rabbitmq", "enabled"):
        env.update(RABBITMQ_HOST=answers.get("rabbitmq", "host"), RABBITMQ_PORT=answers.get("rabbitmq", "port"),
                   RABBITMQ_USER=answers.get("rabbitmq", "user"))
        if answers.get("rabbitmq", "virtual-host") != "/":
            env["SPRING_RABBITMQ_VIRTUALHOST"] = answers.get("rabbitmq", "virtual-host")
    else:
        env["OMB_RABBITMQ_ENABLED"] = "false"
    if answers.yes("ibmmq", "enabled"):
        env.update(IBMMQ_CONN_NAME=answers.get("ibmmq", "connection"), IBMMQ_QMGR=answers.get("ibmmq", "queue-manager"),
                   IBMMQ_CHANNEL=answers.get("ibmmq", "channel"), IBMMQ_USER=answers.get("ibmmq", "user"))
    else:
        env["OMB_IBMMQ_ENABLED"] = "false"
    return env


def role_variables(answers, images):
    """The variables of the role omb_rhel without passwords."""
    values = {
        "omb_image": images["bridge"]["name"],
        "omb_version": images["bridge"]["tag"],
        "omb_postgres_image": images["postgres"]["reference"],
        # The installer installs the packages itself. Thus a host without package source also works.
        "omb_install_packages": False,
        # The version is exact, so there is no newer image under the same tag.
        "omb_auto_update": False,
        "omb_config": bridge_config(answers),
        "omb_environment": bridge_environment(answers),
        "omb_database": answers.get("database", "type"),
        "omb_http_port": int(answers.get("web", "port")),
        "omb_management_port": int(answers.get("web", "management-port")),
        "omb_management_address": answers.get("web", "management-address"),
        "omb_firewall": answers.yes("web", "open-firewall"),
    }
    if answers.get("database", "type") == "external":
        values["omb_database_url"] = answers.get("database", "url")
        values["omb_database_user"] = answers.get("database", "user")
    return values


# The release ------------------------------------------------------------------------------------

class Release:
    """The files next to the installer: version, image digests and, in the offline archive, the images."""

    def __init__(self, folder=HERE):
        self.folder = folder
        try:
            with open(os.path.join(folder, "release.json")) as f:
                data = json.load(f)
        except FileNotFoundError:
            raise InstallError("release.json is missing. Run omb-install from the folder of the unpacked archive")
        self.version = data["version"]
        self.images = data["images"]
        # The processor type of the images in an offline archive, or None.
        self.offline = data.get("offline")

    def references(self, answers):
        """The images to run. Online, they have the digest of the release. Offline, they have the loaded tag."""
        result = {}
        for key, image in self.images.items():
            name = answers.get("images", key) or image["name"]
            reference = "%s:%s" % (name, image["tag"])
            if not self.offline:
                reference += "@" + image["digest"]
            result[key] = {"name": name, "tag": reference[len(name) + 1:], "reference": reference}
        return result


# The bridge host --------------------------------------------------------------------------------

class System:
    """Commands and files of the bridge host. The tests replace it."""

    def run(self, cmd, input=None, env=None):
        return subprocess.run(cmd, input=input, text=True, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def show(self, cmd):
        """Runs a command with its output in the terminal."""
        return subprocess.run(cmd).returncode

    def stream(self, cmd, env, log, on_line):
        """Runs a command, writes its output to a log file and gives each line to on_line."""
        with subprocess.Popen(cmd, env=env, text=True, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, errors="replace") as process:
            for line in process.stdout:
                log.write(line)
                on_line(line.rstrip("\n"))
        return process.returncode

    def is_root(self):
        return os.geteuid() == 0

    def machine(self):
        return platform.machine()

    def memory_mb(self):
        return os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") // (1024 * 1024)

    def free_mb(self, path):
        while not os.path.exists(path):
            path = os.path.dirname(path)
        return shutil.disk_usage(path).free // (1024 * 1024)

    def port_free(self, port):
        """False when a program listens on the port, on any address."""
        for table in ("/proc/net/tcp", "/proc/net/tcp6"):
            try:
                with open(table) as f:
                    rows = [line.split() for line in f.readlines()[1:]]
            except FileNotFoundError:
                continue
            # Column 2 is <address>:<port> in hexadecimal. The state 0A is LISTEN.
            if any(int(row[1].rsplit(":", 1)[1], 16) == port and row[3] == "0A" for row in rows):
                return False
        return True

    def reach(self, host, port):
        """None when the connection works, otherwise the reason."""
        try:
            socket.create_connection((host.strip("[]"), port), timeout=5).close()
            return None
        except OSError as error:
            return str(error)

    def http_status(self, url):
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(url, timeout=10) as response:
                return response.status
        except urllib.error.HTTPError as error:
            return error.code
        except OSError:
            return None

    def host_name(self):
        return socket.getfqdn()


class Checks:
    """The results of the checks, shown one per line."""

    def __init__(self, say):
        self.say = say
        self.errors = 0

    def ok(self, text):
        self.say("  OK    " + text)

    def warn(self, text):
        self.say("  WARN  " + text)

    def error(self, text):
        self.errors += 1
        self.say("  ERROR " + text)


def jdbc_address(url):
    """(host, port) of the first server in a JDBC URL."""
    first = url[len("jdbc:postgresql://"):].split("/")[0].split(",")[0]
    match = re.fullmatch(r"(\[[^\]]+\]|[^:]+)(?::(\d+))?", first)
    if not match:
        raise InstallError("[database] url: no server in " + url)
    return match.group(1), int(match.group(2) or 5432)


class Installer:
    """The commands on the bridge host."""

    def __init__(self, release, system=None, terminal=None, root="/"):
        self.release = release
        self.system = system or System()
        self.terminal = terminal or Terminal()
        self.root = root
        self.state_dir = self.path("var/lib/omb-installer")
        self.log_file = self.path("var/log/omb-installer.log")

    def path(self, name):
        return os.path.join(self.root, name)

    # State

    def state(self):
        try:
            with open(os.path.join(self.state_dir, "state.json")) as f:
                return json.load(f)
        except FileNotFoundError:
            return {}
        except ValueError:
            raise InstallError("%s/state.json is damaged" % self.state_dir)

    def saved_answers(self):
        try:
            with open(os.path.join(self.state_dir, "answers.ini")) as f:
                return Answers.parse(f.read(), "saved answers")
        except FileNotFoundError:
            return None

    def write(self, name, text):
        """Writes a file that only root can read. A crash does not leave half a file."""
        os.makedirs(self.state_dir, mode=0o700, exist_ok=True)
        fd, temporary = tempfile.mkstemp(dir=self.state_dir)
        with os.fdopen(fd, "w") as f:
            f.write(text)
        os.replace(temporary, os.path.join(self.state_dir, name))

    def save(self, answers, status):
        """Status "installing" stays after a failed run. "completed" is the last version that became healthy."""
        completed = self.release.version if status == "installed" else self.state().get("completed")
        self.write("answers.ini", answers.text())
        self.write("state.json", json.dumps({
            "version": self.release.version, "status": status, "completed": completed,
            "database": answers.get("database", "type"),
            "changed": time.strftime("%Y-%m-%dT%H:%M:%S%z")}, indent=2) + "\n")

    def secret_exists(self, variable):
        name = secret_name(ADMIN_HASH if variable == "ADMIN_PASSWORD" else variable)
        return self.podman_has("secret", name)

    def podman_has(self, kind, name):
        try:
            return self.system.run(["podman", kind, "exists", name]).returncode == 0
        except FileNotFoundError:
            return False

    def current_secret(self, variable):
        """The value of a Podman secret. The role writes all secrets again, thus it needs the old values."""
        result = self.system.run(["podman", "secret", "inspect", "--showsecret", "--format", "{{.SecretData}}",
                                  secret_name(variable)])
        if result.returncode != 0:
            raise InstallError("cannot read the Podman secret %s: %s" % (secret_name(variable), result.stderr.strip()))
        return result.stdout[:-1] if result.stdout.endswith("\n") else result.stdout

    # Checks

    def refuse_other_installation(self):
        """Stops for an installation that this version of the installer cannot change."""
        state = self.state()
        if not state:
            found = [p for p in ("etc/containers/systemd/omb.container", "etc/omb/application.yml")
                     if os.path.exists(self.path(p))]
            if found:
                raise InstallError("the bridge is installed without this installer (/%s exists). "
                                   "Change it with the Ansible role omb_rhel" % found[0])
        elif state["completed"] not in (None, self.release.version):
            raise InstallError("version %s is installed. This installer installs %s and cannot update yet"
                               % (state["completed"], self.release.version))
        return state

    def check_host(self, checks):
        system = self.system
        if not system.is_root():
            raise InstallError("run omb-install with sudo")
        release = {}
        try:
            with open(self.path("etc/os-release")) as f:
                release = dict(re.findall(r'^(\w+)="?([^"\n]*)"?$', f.read(), re.M))
        except FileNotFoundError:
            pass
        name = "%s %s" % (SYSTEMS.get(release.get("ID"), release.get("NAME", "unknown system")), release.get("VERSION_ID", ""))
        major, _, minor = release.get("VERSION_ID", "").partition(".")
        if release.get("ID") not in SYSTEMS or major != "9":
            checks.error("%s: the installer needs RHEL 9, Rocky Linux 9 or AlmaLinux 9" % name)
        elif not minor.isdigit() or int(minor) < 5:
            checks.error("%s: version 9.5 or later is necessary, because the bridge needs Podman 5" % name)
        else:
            checks.ok("%s, %s" % (name, system.machine()))
        arch = ARCHITECTURES.get(system.machine())
        if not arch:
            checks.error("processor type %s: the images are for x86_64 and aarch64" % system.machine())
        elif self.release.offline and self.release.offline != arch:
            checks.error("this offline archive has %s images, but the host needs %s" % (self.release.offline, arch))
        self.check_packages(checks)
        try:
            selinux = system.run(["getenforce"]).stdout.strip() or "unknown"
        except FileNotFoundError:
            selinux = "unknown"
        if selinux == "Enforcing":
            checks.ok("SELinux enforcing")
        else:
            checks.warn("SELinux is %s. Enforcing is recommended" % selinux.lower())
        if system.memory_mb() < 1800:
            checks.warn("%d MB of memory. 2 GB or more is recommended" % system.memory_mb())
        # The images need about 1 GB, and the offline archive needs the same space again during the load.
        free = system.free_mb(self.path("var/lib/containers"))
        if free < 3000:
            checks.error("%d MB free in /var/lib/containers. 3 GB is necessary" % free)
        else:
            checks.ok("%d GB free in /var/lib/containers" % (free // 1024))

    def missing_packages(self):
        return [p for p in PACKAGES if self.system.run(["rpm", "-q", p]).returncode != 0]

    def check_packages(self, checks):
        missing = self.missing_packages()
        for package in missing:
            if self.system.run(["dnf", "-q", "list", "--available", package]).returncode != 0:
                checks.error("package %s is not installed, and dnf does not find it" % package)
            else:
                checks.ok("package %s is available (the installer installs it)" % package)
        if "podman" not in missing:
            version = self.system.run(["podman", "--version"]).stdout.split()[-1:]
            if not version or not version[0].split(".")[0].isdigit() or int(version[0].split(".")[0]) < 5:
                checks.error("Podman %s: version 5 or later is necessary" % "".join(version))
            else:
                checks.ok("Podman " + version[0])

    def bridge_runs(self):
        return self.system.run(["systemctl", "is-active", "omb.service"]).returncode == 0

    def check_answers(self, checks, answers, previous=None):
        """Examines the ports and the connections of the answers."""
        used = set()
        if previous and self.bridge_runs():
            used = {previous.get("web", "port"), previous.get("web", "management-port")}
        for key in ("port", "management-port"):
            port = answers.get("web", key)
            if port in used:
                continue
            if self.system.port_free(int(port)):
                checks.ok("port %s is free" % port)
            else:
                checks.error("port %s is not free" % port)
        if answers.get("database", "type") == "external":
            self.check_connection(checks.error, checks.ok, "database", *jdbc_address(answers.get("database", "url")))
        if answers.yes("rabbitmq", "enabled"):
            self.check_connection(checks.warn, checks.ok, "RabbitMQ", answers.get("rabbitmq", "host"),
                                  int(answers.get("rabbitmq", "port")))
        if answers.yes("ibmmq", "enabled"):
            for host, port in re.findall(r"([^,(]+)\((\d+)\)", answers.get("ibmmq", "connection")):
                self.check_connection(checks.warn, checks.ok, "IBM MQ", host, int(port))

    def check_connection(self, bad, good, name, host, port):
        reason = self.system.reach(host, port)
        if reason:
            bad("%s: no connection to %s:%d (%s)" % (name, host, port, reason))
        else:
            good("%s: connection to %s:%d" % (name, host, port))

    # Commands

    def check(self, answers=None):
        self.terminal.say("Open Message Bridge %s - installer\n\nChecks" % self.release.version)
        checks = Checks(self.terminal.say)
        self.check_host(checks)
        state = self.refuse_other_installation()
        previous = self.saved_answers()
        if state:
            checks.ok("installed: version %s (%s)" % (state["version"], state["status"]))
        answers = answers or previous
        if answers:
            answers.complete()
            self.refuse_other_database(state, answers)
        self.check_answers(checks, answers or Answers({"database": {"type": "container"}}), previous)
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        self.terminal.say("\nThe host is correct. Nothing changed.")

    def refuse_other_database(self, state, answers):
        if state.get("completed") and state["database"] != answers.get("database", "type"):
            raise InstallError("the installation uses the database type %s. The installer does not change the type, "
                               "because the bridge then forgets the delivered messages and its routes" % state["database"])

    def install(self, answers=None, given=None, yes=False):
        say = self.terminal.say
        say("Open Message Bridge %s - installer\n\nChecks" % self.release.version)
        checks = Checks(say)
        self.check_host(checks)
        state = self.refuse_other_installation()
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        installed = bool(state.get("completed"))
        previous = self.saved_answers()
        interactive = answers is None
        if interactive:
            if not self.terminal.interactive():
                raise InstallError("no terminal for the questions. Use --answers <file> --yes")
            answers = self.saved_answers() or Answers()
            ask_questions(self.terminal, answers, installed)
        answers.complete()
        self.refuse_other_database(state, answers)
        given = given or {}
        if self.terminal.interactive() and not yes:
            given = ask_passwords(self.terminal, answers, given, self.secret_exists)
        missing = [n for n in password_names(answers) if n not in given and not self.secret_exists(n)]
        if missing:
            raise InstallError("missing passwords: %s. Set a password file in the answer file, or the variable %s"
                               % (", ".join(missing), ", ".join("OMB_INSTALL_" + n for n in missing)))
        new_database = answers.get("database", "type") == "container" and not self.secret_exists("DB_PASSWORD")
        if new_database and self.podman_has("volume", "omb-postgres"):
            raise InstallError("the Podman volume omb-postgres exists, but its password (Podman secret omb-db-password) "
                               "is missing. Restore the secret, or remove the volume if you do not need its data")
        say("\nPorts and connections")
        checks = Checks(say)
        self.check_answers(checks, answers, previous)
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        self.show_plan(answers, given, new_database)
        if not yes:
            if not self.terminal.interactive():
                raise InstallError("add --yes to install without a question. Nothing changed")
            if not ask_yes(self.terminal, "Continue?", False):
                say("Nothing changed.")
                return
        self.apply(answers, given, new_database)

    def show_plan(self, answers, given, new_database):
        say = self.terminal.say
        services = "omb.service"
        if answers.get("database", "type") == "container":
            services = "omb-postgres.service and omb.service"
        say("\nThe installer will do this:")
        missing = self.missing_packages()
        if missing:
            say("  - install with dnf: " + ", ".join(missing))
        say("  - %s the images" % ("load" if self.release.offline else "download"))
        say("  - write /etc/omb/application.yml")
        changed = len(given) + new_database
        say("  - store %d password(s) as Podman secrets" % changed if changed else "  - keep the current passwords")
        say("  - start %s" % services)
        if answers.yes("web", "open-firewall"):
            say("  - open port %s in firewalld, if firewalld runs" % answers.get("web", "port"))

    def secrets(self, answers, given, new_database):
        """All secrets for the role: the given passwords, and the current values of the others."""
        values = {}
        for name in password_names(answers):
            if name == "ADMIN_PASSWORD":
                values[ADMIN_HASH] = password_hash(given[name]) if name in given else self.current_secret(ADMIN_HASH)
            else:
                values[name] = given[name] if name in given else self.current_secret(name)
        if answers.get("database", "type") == "container":
            values["DB_PASSWORD"] = secrets.token_urlsafe(32) if new_database else self.current_secret("DB_PASSWORD")
        database = values.pop("DB_PASSWORD")
        return {"secrets": values, "database_password": database}

    def apply(self, answers, given, new_database):
        say = self.terminal.say
        say("\nInstallation")
        packages = self.missing_packages()
        if packages and self.system.show(["dnf", "-y", "install"] + packages) != 0:
            raise InstallError("dnf cannot install %s" % ", ".join(packages))
        images = self.release.references(answers)
        self.fetch_images(answers, images)
        # Read the current secrets before the first change of the bridge.
        passwords = self.secrets(answers, given, new_database)
        previous = self.saved_answers()
        self.save(answers, "installing")
        self.run_role(role_variables(answers, images), passwords)
        self.close_old_port(previous, answers)
        self.save(answers, "installed")
        say("  OK    omb.service is healthy")
        port = answers.get("web", "management-port")
        if self.system.http_status("http://%s:%s/actuator/health/readiness" % (self.local_address(answers), port)) != 200:
            say("  WARN  The bridge runs, but a connection is not ready. Look at the overview in the web UI.")
        say("\nWeb UI: http://%s:%s (user %s)" % (self.system.host_name(), answers.get("web", "port"),
                                                 answers.get("web", "admin-user")))
        say("Add the routes in the web UI under Configuration.")

    def close_old_port(self, previous, answers):
        """The role opens the port of the web UI, but it does not know the port of the last run."""
        if not previous or previous.get("web", "port") == answers.get("web", "port"):
            return
        if not previous.yes("web", "open-firewall"):
            return
        try:
            if self.system.run(["firewall-cmd", "--state"]).returncode != 0:
                return
        except FileNotFoundError:
            return
        port = "--remove-port=%s/tcp" % previous.get("web", "port")
        self.system.run(["firewall-cmd", port])
        self.system.run(["firewall-cmd", "--permanent", port])

    @staticmethod
    def local_address(answers):
        address = answers.get("web", "management-address")
        return "127.0.0.1" if address == "0.0.0.0" else address

    def fetch_images(self, answers, images):
        wanted = ["bridge"] + (["postgres"] if answers.get("database", "type") == "container" else [])
        for key in wanted:
            if self.release.offline:
                self.load_image(self.release.images[key], images[key]["reference"])
                continue
            reference = images[key]["reference"]
            if self.podman_has("image", reference):
                continue
            self.terminal.say("  Download %s" % reference)
            for attempt in (1, 2, 3):
                if self.system.show(["podman", "pull", "-q", reference]) == 0:
                    break
                if attempt == 3:
                    raise InstallError("cannot download %s. For a host without internet access, use the offline "
                                       "archive or [images] in the answer file" % reference)
                time.sleep(5 * attempt)

    def load_image(self, image, reference):
        path = os.path.join(self.release.folder, image["file"])
        self.terminal.say("  Load %s" % reference)
        digest = hashlib.sha256()
        try:
            with open(path, "rb") as f:
                for block in iter(lambda: f.read(1 << 20), b""):
                    digest.update(block)
        except OSError as error:
            raise InstallError("cannot read %s: %s" % (path, error))
        if digest.hexdigest() != image["sha256"]:
            raise InstallError("%s is damaged. Copy the archive to the host again" % image["file"])
        result = self.system.run(["podman", "load", "-q", "-i", path])
        if result.returncode != 0:
            raise InstallError("podman cannot load %s: %s" % (image["file"], result.stderr.strip()))
        loaded = "%s:%s" % (image["name"], image["tag"])
        if reference != loaded and self.system.run(["podman", "tag", loaded, reference]).returncode != 0:
            raise InstallError("podman cannot tag %s" % reference)

    def run_role(self, variables, passwords):
        """Runs the role omb_rhel on this host. The passwords go only through the environment of the process."""
        with tempfile.TemporaryDirectory(prefix="omb-installer-") as work:
            vars_file = os.path.join(work, "vars.json")
            with open(vars_file, "w") as f:
                json.dump(variables, f)
            env = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "HOME": "/root", "LC_ALL": "C.UTF-8",
                   "PYTHONDONTWRITEBYTECODE": "1", "ANSIBLE_HOME": work, "ANSIBLE_LOCAL_TEMP": work,
                   "ANSIBLE_REMOTE_TEMP": work, "ANSIBLE_CONFIG": os.path.join(self.release.folder, "ansible.cfg"),
                   "ANSIBLE_COLLECTIONS_PATH": self.release.folder,
                   "OMB_INSTALLER_PASSWORDS": json.dumps(passwords)}
            cmd = ["/usr/bin/ansible-playbook", "-i", "localhost,", "-c", "local",
                   os.path.join(self.release.folder, "playbook.yml"), "-e", "@" + vars_file]
            fd = os.open(self.log_file, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "a") as log:
                log.write("\n=== %s install %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), self.release.version))
                code = self.system.stream(cmd, env, log, self.progress)
            if code != 0:
                self.explain_failure()

    def progress(self, line):
        match = re.match(r"TASK \[(?:[\w.]+ : )?(.+?)\] \*", line)
        # The installer installed the packages before, so the role skips this task.
        if match and not match.group(1).startswith(("Gathering Facts", "Install Podman")):
            self.terminal.say("  ...   " + match.group(1))

    def explain_failure(self):
        say = self.terminal.say
        with open(self.log_file) as f:
            for line in f.read().splitlines()[-25:]:
                say("  | " + line)
        journal = self.system.run(["journalctl", "-u", "omb.service", "-n", "20", "--no-pager", "-o", "cat"]).stdout
        if journal.strip():
            say("\nLast lines of the bridge (journalctl -u omb):")
            for line in journal.splitlines():
                say("  | " + line)
        raise InstallError("the installation failed (log: /var/log/omb-installer.log). Correct the cause and run "
                           "omb-install install again")

    def status(self):
        """Shows the installation. Gives False when the bridge is not healthy."""
        say = self.terminal.say
        if not self.system.is_root():
            raise InstallError("run omb-install with sudo")
        state, answers = self.state(), self.saved_answers()
        if not state or not answers:
            say("The installer has installed nothing on this host.")
            return False
        say("Version    %s (%s, %s)" % (state["version"], state["status"], state["changed"]))
        good = state["status"] == "installed"
        services = ["omb.service"]
        if answers.get("database", "type") == "container":
            services += ["omb-postgres.service", "omb-postgres-backup.timer"]
        for service in services:
            active = self.system.run(["systemctl", "is-active", service]).stdout.strip() or "unknown"
            good = good and active == "active"
            say("Service    %s: %s" % (service, active))
        base = "http://%s:%s/actuator/health/" % (self.local_address(answers), answers.get("web", "management-port"))
        healthy = self.system.http_status(base + "liveness") == 200
        ready = self.system.http_status(base + "readiness") == 200
        say("Health     %s" % ("UP" if healthy else "DOWN"))
        say("Ready      %s" % ("yes" if ready else "no (a connection or the database is not available)"))
        if answers.get("database", "type") == "container":
            dumps = sorted(glob.glob(self.path("var/lib/omb/backup/omb-*.dump")), key=os.path.getmtime)
            say("Last dump  %s" % (time.strftime("%Y-%m-%d %H:%M", time.localtime(os.path.getmtime(dumps[-1])))
                                   if dumps else "none yet (each day at 02:00)"))
        return good and healthy and ready


# Over SSH ---------------------------------------------------------------------------------------

class Remote:
    """Copies the installer to the bridge host and runs it there."""

    def __init__(self, release, host, user=None, port=None, terminal=None, run=subprocess.run):
        if host.startswith("-") or (user and user.startswith("-")):
            raise InstallError("the host or the user is not correct")
        self.release = release
        self.target = "%s@%s" % (user, host) if user else host
        self.port = port
        self.terminal = terminal or Terminal()
        self.run = run

    def ssh(self, *options):
        port = ["-p", str(self.port)] if self.port else []
        # One login for all steps: the first connection stays open for the others.
        shared = ["-o", "ControlMaster=auto", "-o", "ControlPersist=60", "-o", "ControlPath=" + self.socket]
        return ["ssh"] + shared + port + list(options) + [self.target]

    def archive(self, target, images):
        """Writes the files of the installer as tar stream. The host gets no owner names of this computer."""
        def clean(info):
            name = os.path.basename(info.name)
            if name == "__pycache__" or name.startswith("._") or name == ".DS_Store":
                return None
            info.uid = info.gid = 0
            info.uname = info.gname = ""
            return info
        with tarfile.open(fileobj=target, mode="w|") as tar:
            for name in sorted(os.listdir(self.release.folder)):
                if images or name != "images":
                    tar.add(os.path.join(self.release.folder, name), arcname=name, filter=clean)

    def execute(self, command, answers=None, passwords=None, yes=False):
        """Gives the exit code of the installer on the host."""
        with tempfile.TemporaryDirectory(prefix="omb-", dir="/tmp") as local:
            self.socket = os.path.join(local, "s")
            self.terminal.say("Copy the installer to %s" % self.target)
            folder = self.copy(images=command == "install")
            try:
                return self.start(folder, command, answers, passwords, yes)
            finally:
                self.run(self.ssh("-o", "LogLevel=ERROR") + ["rm -rf -- " + folder])
                self.run(self.ssh("-O", "exit"), stderr=subprocess.DEVNULL)

    def copy(self, images):
        remote = "umask 077 && d=$(mktemp -d /var/tmp/omb-installer.XXXXXXXX) && tar -xf - -C $d && echo $d"
        with tempfile.TemporaryFile() as stream:
            self.archive(stream, images)
            stream.seek(0)
            result = self.run(self.ssh() + [remote], stdin=stream, stdout=subprocess.PIPE)
        folder = (result.stdout or b"").decode().strip()
        if result.returncode != 0 or not re.fullmatch(r"/var/tmp/omb-installer\.[A-Za-z0-9]{8}", folder):
            raise InstallError("cannot copy the installer to %s" % self.target)
        return folder

    def start(self, folder, command, answers, passwords, yes):
        # /var/tmp can have the mount option noexec, thus python3 starts the installer.
        program = "python3 %s/omb-install %s" % (folder, command)
        if answers is not None:
            text = answers.text().encode()
            result = self.run(self.ssh() + ["umask 077 && cat > %s/answers.ini" % folder], input=text)
            if result.returncode != 0:
                raise InstallError("cannot copy the answers to %s" % self.target)
            program += " --answers %s/answers.ini" % folder
        if command != "install" or not yes:
            return self.run(self.ssh("-t") + ["sudo " + program]).returncode
        # Without questions: the passwords go through the encrypted input of ssh, not through a file or a command line.
        sudo, first = "sudo -n", ""
        if self.run(self.ssh() + ["sudo -n true"], stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0:
            if not self.terminal.interactive():
                raise InstallError("sudo on %s needs a password, and there is no terminal to ask for it" % self.target)
            sudo, first = "sudo -S -p ''", self.terminal.secret("Password of sudo on %s: " % self.target) + "\n"
        data = first + json.dumps(passwords or {}) + "\n"
        return self.run(self.ssh() + ["%s %s --yes --passwords-stdin" % (sudo, program)], input=data.encode()).returncode


# Command line -----------------------------------------------------------------------------------

@contextlib.contextmanager
def lock(path="/run/omb-installer.lock"):
    """Only one installer runs at a time."""
    with open(path, "w") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise InstallError("another omb-install runs on this host")
        yield


def arguments(argv):
    parser = argparse.ArgumentParser(prog="omb-install", description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    remote = argparse.ArgumentParser(add_help=False)
    remote.add_argument("--host", help="run on this bridge host over SSH")
    remote.add_argument("--user", help="SSH user (default: from the SSH configuration)")
    remote.add_argument("--port", type=int, help="SSH port (default: from the SSH configuration)")
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("check", parents=[remote], help="examine the host, change nothing")
    p.add_argument("--answers", help="also examine the connections of this answer file")
    p = sub.add_parser("install", parents=[remote], help="install the bridge, or change its settings")
    p.add_argument("--answers", help="answer file, instead of the questions")
    p.add_argument("--yes", action="store_true", help="install without the last question")
    p.add_argument("--passwords-stdin", action="store_true", help=argparse.SUPPRESS)
    sub.add_parser("status", parents=[remote], help="show the installation")
    args = parser.parse_args(argv)
    if not args.host and (args.user or args.port):
        parser.error("--user and --port need --host")
    if args.command == "install" and args.yes and not args.answers:
        parser.error("--yes needs --answers")
    if args.command == "install" and args.host and args.answers and not args.yes:
        parser.error("over SSH, --answers needs --yes. To see the result of the checks first, run: check --answers")
    return args


def read_answers(path):
    try:
        with open(path) as f:
            return Answers.parse(f.read(), path)
    except (OSError, UnicodeDecodeError) as error:
        raise InstallError("cannot read the answer file: %s" % error)


def main(argv=None):
    args = arguments(argv)
    try:
        release = Release()
        answers = read_answers(args.answers) if getattr(args, "answers", None) else None
        given = {}
        if args.command == "install" and answers:
            answers.complete()
            if args.passwords_stdin:
                given = json.loads(sys.stdin.readline())
            else:
                given = given_passwords(answers, os.path.dirname(os.path.abspath(args.answers)), os.environ)
        if args.host:
            return Remote(release, args.host, args.user, args.port).execute(
                args.command, answers, given, getattr(args, "yes", False))
        installer = Installer(release)
        if args.command == "status":
            return 0 if installer.status() else 1
        if not installer.system.is_root():
            raise InstallError("run omb-install with sudo")
        with lock():
            if args.command == "check":
                installer.check(answers)
            else:
                installer.install(answers, given, args.yes)
    except InstallError as error:
        print("ERROR: %s" % error, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nstopped", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
