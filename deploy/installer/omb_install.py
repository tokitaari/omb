"""Installer of Open Message Bridge for RHEL, Rocky Linux and AlmaLinux 8, 9 and 10, Ubuntu 26.04 and Kubernetes.

Run it on the bridge host with sudo, or on an admin computer with --host. Over SSH, the installer
copies itself to the bridge host and runs there. The Ansible role omb_rhel does the installation.
With --kubernetes, it runs on a computer with helm and kubectl and installs the Helm chart.
Guide: docs/installation-guide.md, "Install on Linux with the installer" and "Install on Kubernetes
with the installer".

Commands:
  check      examine the host and the connections of an answer file, change nothing
  install    ask the questions (or read --answers), show the changes, then install
  update     dump the database, install the version of this archive, go back if it does not become healthy
  status     show the installed version, the services, the health and the last database dump
  uninstall  remove the bridge and keep its data, or also delete the data with --delete-data

Needs only Python 3.6 or later, the Python of version 8. On the bridge host, it installs Podman and ansible-core with dnf or apt.
"""
import argparse
import configparser
import contextlib
import fcntl
import getpass
import glob
import hashlib
import io
import ipaddress
import json
import os
import platform
import re
import secrets
import shlex
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PACKAGES = ["podman", "container-selinux", "ansible-core"]
# In version 8, podman-plugins gives the containers their names in the DNS of the container network.
PACKAGES_8 = ["podman", "podman-plugins", "container-selinux", "ansible-core"]
UBUNTU_PACKAGES = ["podman", "aardvark-dns", "ansible-core"]
# The files of the archive (dev/build-installer.py). Only these go to a host over SSH, because the user can put
# passwords and keys into the same folder.
SHIPPED = {"LICENSE", "NOTICE", "README.txt", "ansible.cfg", "ansible_collections", "answers-example.ini", "branding-example",
           "chart", "images", "omb-install", "omb_install.py", "omb_install_kubernetes.py", "playbook.yml", "release.json"}
# The role gives its ufw rules this comment.
UFW_COMMENT = "Open Message Bridge"
SYSTEMS = {"rhel": "Red Hat Enterprise Linux", "rocky": "Rocky Linux", "almalinux": "AlmaLinux", "ubuntu": "Ubuntu"}
ARCHITECTURES = {"x86_64": "amd64", "aarch64": "arm64"}
ADMIN_HASH = "OMB_ADMIN_PASSWORD_HASH"
# The role writes these variables. A named connection cannot use them.
RESERVED = {"RABBITMQ_PASSWORD", "IBMMQ_PASSWORD", "OMB_DB_PASSWORD", "DB_PASSWORD", ADMIN_HASH}
# The files that the role writes. An update saves them first, and "uninstall" removes the units.
# Version 8 has normal services in the place of the Quadlet units.
UNITS = ["etc/containers/systemd/omb.*", "etc/containers/systemd/omb-postgres*", "etc/systemd/system/omb.service",
         "etc/systemd/system/omb-postgres.service", "etc/systemd/system/omb-postgres-backup.*"]
CONFIG = "etc/omb/application.yml"
BRANDING = "etc/omb/branding"
BACKUP = "var/lib/omb/backup"
# The certificate of the web UI. Its key is the Podman secret omb-web.tls-key.
# No variable of the user can have a point, thus no variable has the same secret.
CERTIFICATE = "etc/omb/tls/web.crt"
WEB_KEY = "WEB.TLS_KEY"
# This name in a certificate shows that the installer made it.
CERTIFICATE_MAKER = "Open Message Bridge installer"
# Apple systems refuse a server certificate with more days.
CERTIFICATE_DAYS = 825
# "install" makes a new self-signed certificate when fewer days remain.
RENEW_DAYS = 90
# The key comes with the passwords, not from a file. Only for the copy of the answers on the bridge host.
KEY_FOLLOWS = "-"
# After "uninstall", the state stays because the data stays.
REMOVED = ("uninstalling", "uninstalled")

# The sections and keys of the answer file, with their defaults.
DEFAULTS = {
    "database": {"type": "external", "url": "", "user": "omb", "password-file": ""},
    "rabbitmq": {"enabled": "no", "host": "", "port": "5672", "virtual-host": "/", "user": "omb",
                 "password-file": ""},
    "ibmmq": {"enabled": "no", "connection": "", "queue-manager": "", "channel": "", "user": "",
              "password-file": ""},
    "web": {"https": "no", "certificate": "", "certificate-key": "", "certificate-names": "", "port": "8080", "management-port": "8081", "management-address": "127.0.0.1",
            "open-firewall": "yes", "admin-user": "admin", "admin-password-file": ""},
    "branding": {"folder": ""},
    "images": {"bridge": "", "postgres": ""},
    # Only with --kubernetes.
    "kubernetes": {"image-pull-secret": "", "database-instances": "1", "database-size": "5Gi", "storage-class": ""},
}
HOST = r"[A-Za-z0-9._-]+|\[[0-9A-Fa-f:]+\]"
NAME = r"[A-Za-z0-9._@/-]+"
PORT = r"[0-9]{1,5}"
CERTIFICATE_NAME = r"(?:\*\.)?[A-Za-z0-9.-]+|[0-9A-Fa-f:.]+"
USER_NAME = r"[A-Za-z0-9._@-]+"
ROLES = ("viewer", "operator", "admin")
CHECKED = {
    ("database", "type"): r"external|container|cloudnativepg",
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
    ("web", "https"): r"yes|no",
    ("web", "certificate-names"): r"|(?:%s)(?:\s*,\s*(?:%s))*" % (CERTIFICATE_NAME, CERTIFICATE_NAME),
    ("web", "port"): PORT,
    ("web", "management-port"): PORT,
    ("web", "management-address"): r"[0-9.]+",
    ("web", "open-firewall"): r"yes|no",
    ("web", "admin-user"): USER_NAME,
    ("images", "bridge"): r"|[a-z0-9._:/-]+",
    ("images", "postgres"): r"|[a-z0-9._:/-]+",
    ("kubernetes", "image-pull-secret"): r"|[a-z0-9.-]+",
    ("kubernetes", "database-instances"): r"[1-9]",
    ("kubernetes", "database-size"): r"[1-9][0-9]*(Mi|Gi|Ti)",
    ("kubernetes", "storage-class"): r"|[a-z0-9.-]+",
}

# The branding settings that name a file, without "-", with the limits of the bridge in KB.
BRANDING_SETTINGS = "branding.yml"
BRANDING_FILES = {"logo": 512, "logodark": 512, "favicon": 512, "customcss": 256, "font.regular": 1024,
                  "font.bold": 1024, "footer.logo": 512, "footer.logodark": 512}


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
        # More users of the web UI: name -> role and password file (or empty).
        self.users = {}
        # False: nobody gave these answers, they only stand in for the check of the host.
        self.chosen = True
        # The files of the branding: name -> content. Empty without branding.
        self.branding = {}
        # Your own certificate and its key as PEM text. Empty for a self-signed certificate.
        self.certificate = self.certificate_key = ""
        # An update keeps the certificate, because the way back to the old version needs the same key.
        self.keep_certificate = False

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
            if section.split()[:1] == ["user"]:
                answers.add_user(section[len("user"):].strip(), parser[section], where)
                continue
            if section not in DEFAULTS:
                raise InstallError("%s: unknown section [%s] (sections: %s, user <name>, secrets)" % (
                    where, section, ", ".join(DEFAULTS)))
            for key, value in parser[section].items():
                if key not in DEFAULTS[section]:
                    raise InstallError("%s: unknown key %s in [%s] (keys: %s)" % (
                        where, key, section, ", ".join(DEFAULTS[section])))
                answers.set(section, key, value)
        if answers.yes("web", "https") and not parser.has_option("web", "port"):
            answers.set("web", "port", "8443")
        return answers

    def add_user(self, name, keys, where="answer file"):
        check_user_name(name)
        if name in self.users:
            raise InstallError("%s: two sections [user %s]" % (where, name))
        for key in keys:
            if key not in ("role", "password-file"):
                raise InstallError("%s: unknown key %s in [user %s] (keys: role, password-file)" % (where, key, name))
        if keys.get("role") not in ROLES:
            raise InstallError("[user %s] role: use %s" % (name, " or ".join(ROLES)))
        self.users[name] = {"role": keys["role"], "password-file": keys.get("password-file", "")}

    def text(self, branding_folder="", certificate_file=""):
        """The answer file without the names of password files. The branding and the certificate are not on their old path later."""
        lines = ["# Answers of the last omb-install run. Passwords are not in this file."]
        for section, keys in self.values.items():
            if section == "kubernetes" and keys == DEFAULTS[section]:
                continue
            if section == "branding":
                # Without the section, version 0.4 can also read the answers.
                lines += ["", "[branding]", "folder = " + branding_folder] if branding_folder else []
                continue
            lines += ["", "[%s]" % section]
            # Without HTTPS, version 0.6 can also read the answers.
            skipped = ("certificate", "certificate-key") + (() if self.yes("web", "https") else ("https", "certificate-names"))
            lines += ["%s = %s" % (k, v) for k, v in keys.items()
                      if v and not k.endswith("password-file") and not (section == "web" and k in skipped)]
            if section == "web" and certificate_file:
                lines += ["certificate = " + certificate_file, "certificate-key = " + KEY_FOLLOWS]
        for name, user in self.users.items():
            lines += ["", "[user %s]" % name, "role = " + user["role"]]
        lines += ["", "[secrets]"] + ["%s =" % name for name in sorted(self.variables)]
        return "\n".join(lines) + "\n"

    def complete(self, databases=("external", "container")):
        """Stops when a necessary answer is missing, or when the target does not have this type of database."""
        if self.get("database", "type") not in databases:
            raise InstallError("[database] type: use %s here" % " or ".join(databases))
        missing = []
        if self.get("database", "type") == "external" and not self.get("database", "url"):
            missing.append("[database] url")
        if self.yes("rabbitmq", "enabled") and not self.get("rabbitmq", "host"):
            missing.append("[rabbitmq] host")
        if self.yes("ibmmq", "enabled"):
            missing += ["[ibmmq] " + k for k in ("connection", "queue-manager", "channel", "user")
                        if not self.get("ibmmq", k)]
        for key, other in (("certificate", "certificate-key"), ("certificate-key", "certificate")):
            if self.get("web", key) and not self.get("web", other):
                missing.append("[web] " + other)
        if missing:
            raise InstallError("missing answers: " + ", ".join(missing))
        if self.get("web", "certificate") and not self.yes("web", "https"):
            raise InstallError("[web] certificate needs https = yes")
        if self.get("web", "port") == self.get("web", "management-port"):
            raise InstallError("[web] port and management-port must be different")
        check_different_users([self.get("web", "admin-user")] + list(self.users))
        for name in map(user_password, self.users):
            for variable in (name, hash_variable(name)):
                if variable in self.variables:
                    raise InstallError("[secrets] %s: use a different name. For a web UI user, the installer sets the "
                                       "variable %s itself" % (variable, variable))


def check_value(section, key, value):
    pattern = CHECKED.get((section, key))
    if pattern and not re.fullmatch(pattern, value):
        raise InstallError("[%s] %s: the value '%s' is not correct" % (section, key, value))
    if pattern == PORT and not 1 <= int(value) <= 65535:
        raise InstallError("[%s] %s: a port is a number from 1 to 65535" % (section, key))


def check_user_name(name):
    if not re.fullmatch(USER_NAME, name) or len(name) > 64:
        raise InstallError("[user %s]: a user name has a maximum of 64 letters, digits and the characters . _ @ -" % name)
    # The Secret of Kubernetes has this limit. The same answer file is correct on all targets.
    if len(hash_variable(user_password(name))) > 253:
        raise InstallError("[user %s]: the name has too many of the characters . _ @ -" % name)


def check_different_users(names):
    """The login of the bridge ignores the difference between capital and small letters."""
    found = set()
    for name in names:
        if name.lower() in found:
            raise InstallError("two web UI users have the name %s. Capital and small letters are not different" % name.lower())
        found.add(name.lower())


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

class UserPassword(str):
    """The name of the password of a web UI user. A variable in [secrets] can look the same, but it gets no hash."""


def user_password(name):
    """The name of the password of a web UI user. Two different users never get the same name.

    A character that a variable cannot have becomes its hexadecimal code: anna.smith gives WEB_USER_ANNA_2E_SMITH_PASSWORD.
    """
    return UserPassword("WEB_USER_%s_PASSWORD" % re.sub(
        r"[^a-z0-9]", lambda m: "_%02x_" % ord(m.group()), name.lower()).upper())


def hash_variable(name):
    """The variable with the hash for the password of a web UI user, or None for all other passwords."""
    if name == "ADMIN_PASSWORD":
        return ADMIN_HASH
    return "OMB_%s_HASH" % name if isinstance(name, UserPassword) else None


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
    for name, user in answers.users.items():
        names[user_password(name)] = ("Password of the web UI user " + name, user["password-file"])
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


# The branding of the web UI ---------------------------------------------------------------------

def branding_files(text):
    """The files that branding.yml names: setting -> (file name, limit in KB).

    A host has no YAML library before the installation. Thus this function reads only the keys and their
    indentation. The bridge examines all values at its start.
    """
    found, parents, block = {}, [], None
    for number, line in enumerate(text.splitlines(), 1):
        content, indent = line.strip(), len(line) - len(line.lstrip(" "))
        if not content or content.startswith(("#", "---")) or (block is not None and indent > block):
            continue
        block = None
        match = re.match(r"([A-Za-z0-9_.-]+)\s*:(?:\s+(.*))?$", content)
        if content.startswith("- ") or not match:
            continue
        parents = [p for p in parents if p[0] < indent] + [(indent, match.group(1))]
        name, value = ".".join(p[1] for p in parents), match.group(2) or ""
        key = re.sub("[-_]", "", name).lower()
        if key != "omb" and not (key + ".").startswith("omb.branding."):
            raise InstallError("%s, line %d: only settings below omb.branding are possible, not %s" % (BRANDING_SETTINGS, number, name))
        key = key[len("omb.branding."):]
        if value.startswith("{") and key in ("", "font", "footer"):
            raise InstallError("%s, line %d: write each setting of %s on its own line" % (BRANDING_SETTINGS, number, name))
        if value.startswith(("|", ">")):
            block = indent
        if key in BRANDING_FILES:
            quoted = re.match(r"([\"'])(.*?)\1", value)
            value = quoted.group(2) if quoted else re.sub(r"(^|\s+)#.*", "", value)
            if value and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,99}", value):
                raise InstallError("%s, line %d: %s must be the name of a file in the same folder" % (BRANDING_SETTINGS, number, name))
            if value:
                found[name] = (value, BRANDING_FILES[key])
    return found


def read_branding(folder):
    """branding.yml and the files that it names. Other files in the folder have no effect."""
    def read(name, setting=""):
        path = os.path.join(folder, name)
        try:
            with open(path, "rb") as f:
                return f.read()
        except OSError as error:
            raise InstallError("[branding] cannot read %s%s (%s)" % (path, setting, error.strerror))
    files = {BRANDING_SETTINGS: read(BRANDING_SETTINGS)}
    try:
        named = branding_files(files[BRANDING_SETTINGS].decode("utf-8-sig"))
    except UnicodeDecodeError:
        raise InstallError("[branding] %s is not a UTF-8 file" % os.path.join(folder, BRANDING_SETTINGS))
    for setting, (name, limit) in named.items():
        files[name] = read(name, ", the file of " + setting)
        if len(files[name]) > limit * 1024:
            raise InstallError("[branding] %s has more than %d KB" % (os.path.join(folder, name), limit))
    return files


# The certificate of the web UI ------------------------------------------------------------------

@contextlib.contextmanager
def readable(text):
    """The path of a file from which OpenSSL can read a text. On Linux, the file is only in the memory, because it can be a key."""
    with tempfile.NamedTemporaryFile("w", dir="/dev/shm" if os.path.isdir("/dev/shm") else None, prefix="omb-installer-") as f:
        f.write(text)
        f.flush()
        yield f.name


def certificate_name(name):
    """A name or an address in one form, to compare two of them."""
    try:
        return str(ipaddress.ip_address(name.strip()))
    except ValueError:
        return name.strip().lower()


class Certificate:
    """The first certificate of a PEM text."""

    def __init__(self, text):
        try:
            self.der = ssl.PEM_cert_to_DER_cert(re.search(
                r"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", text, re.S).group(0))
            with readable(ssl.DER_cert_to_PEM_cert(self.der)) as path:
                # Python has no public function for this. The function is the same in all versions since 3.6.
                data = ssl._ssl._test_decode_cert(path)
        except (AttributeError, ValueError, ssl.SSLError):
            raise InstallError("the certificate is not a PEM certificate")
        self.start, self.end = (ssl.cert_time_to_seconds(data[key]) for key in ("notBefore", "notAfter"))
        self.names = [certificate_name(value) for kind, value in data.get("subjectAltName", ()) if kind in ("DNS", "IP Address")]
        self.by_installer = (("organizationName", CERTIFICATE_MAKER),) in data["subject"]

    def days(self):
        return int((self.end - time.time()) // 86400)

    def until(self):
        return time.strftime("%Y-%m-%d", time.localtime(self.end))

    def fingerprint(self):
        digest = hashlib.sha256(self.der).hexdigest().upper()
        return ":".join(digest[i:i + 2] for i in range(0, len(digest), 2))

    def has_name(self, name):
        name = certificate_name(name)
        return name in self.names or "*." + name.partition(".")[2] in self.names


def check_certificate(certificate, key):
    """Stops when a browser or the bridge cannot use your own certificate."""
    info = Certificate(certificate)
    if info.end <= time.time():
        raise InstallError("the certificate expired on %s" % info.until())
    if info.start > time.time():
        raise InstallError("the certificate is not valid yet")
    if key:
        check_key(certificate, key)


def check_key(certificate, key):
    """Stops when the key does not agree with the certificate. An expired certificate is correct here."""
    def password():
        raise InstallError("the key of the certificate has a password. The bridge needs a key without a password")
    try:
        with readable(certificate) as certificate_path, readable(key) as key_path:
            ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(certificate_path, key_path, password)
    except (ssl.SSLError, ValueError) as error:
        if "KEY_VALUES_MISMATCH" in str(error) or "KEY_TYPE_MISMATCH" in str(error):
            raise InstallError("the key does not agree with the certificate. The certificate of the host must be the first in its file")
        raise InstallError("the certificate or its key is not correct (%s)" % error)


def read_certificate(answers, folder, certificate, key):
    """Reads your own certificate and its key into the answers."""
    texts = []
    for name, path in (("certificate", certificate), ("certificate-key", key)):
        if path == KEY_FOLLOWS:
            texts.append("")
            continue
        path = os.path.join(folder, os.path.expanduser(path))
        try:
            with open(path) as f:
                text = f.read()
        except (OSError, UnicodeDecodeError) as error:
            raise InstallError("[web] %s: cannot read %s (%s)" % (name, path, error))
        # One file can have both. The certificate is readable for all users of the host, thus the key must not be in it.
        kind = "CERTIFICATE" if name == "certificate" else "[A-Z ]*PRIVATE KEY"
        blocks = re.findall(r"-----BEGIN %s-----.*?-----END %s-----" % (kind, kind), text, re.S)
        if not blocks:
            raise InstallError("[web] %s: %s is not a PEM file with %s" % (
                name, path, "a certificate" if name == "certificate" else "a private key"))
        texts.append("\n".join(blocks if name == "certificate" else blocks[:1]))
    check_certificate(*texts)
    answers.certificate, answers.certificate_key = texts


# The questions ----------------------------------------------------------------------------------

class Terminal:
    """Shows text and asks questions in the terminal."""

    def say(self, text=""):
        # The terminal can go away, for example with the SSH connection. An update must then still go back.
        with contextlib.suppress(OSError):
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


def highlight(text):
    """Bold red text in a terminal. NO_COLOR switches it off."""
    if sys.stdout.isatty() and os.environ.get("TERM", "dumb") != "dumb" and not os.environ.get("NO_COLOR"):
        return "\033[1;31m%s\033[0m" % text
    return text


def confirm_deletion(terminal):
    """The person must type the word. A single key is too easy for a step that nobody can undo."""
    terminal.say("\n  You cannot undo this.")
    return terminal.line('  To delete the data, type "%s" and push Enter: ' % highlight("delete")) == "delete"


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


def ask_questions(terminal, answers, installed, kubernetes=False):
    """Asks all questions. The current answers are the defaults."""
    own = "cloudnativepg" if kubernetes else "container"
    terminal.say("\nDatabase")
    if installed:
        terminal.say("  The type of the database stays: " + answers.get("database", "type"))
    else:
        terminal.say("  1) Existing PostgreSQL (recommended for production)")
        terminal.say("  2) PostgreSQL in the cluster (needs the CloudNativePG operator)" if kubernetes else
                     "  2) PostgreSQL container on this host, with a daily dump")
        default = "2" if answers.get("database", "type") == own else "1"
        choice = ""
        while choice not in ("1", "2"):
            choice = terminal.line("  Select [%s]: " % default) or default
        answers.set("database", "type", "external" if choice == "1" else own)
    if answers.get("database", "type") == "external":
        ask(terminal, answers, "database", "url", "URL (jdbc:postgresql://<host>:5432/<database>)")
        ask(terminal, answers, "database", "user", "User")
    elif kubernetes:
        ask(terminal, answers, "kubernetes", "database-instances", "Instances (3 for automatic failover)")
        ask(terminal, answers, "kubernetes", "database-size", "Size of each volume")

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
    terminal.say("  Named connections (SMB, SFTP, Service Bus and more) read their passwords from variables,")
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
    if not kubernetes:
        ask_https(terminal, answers, installed)
    ask(terminal, answers, "web", "admin-user", "First administrator")
    ask_users(terminal, answers)
    ask_branding(terminal, answers)


def ask_https(terminal, answers, installed):
    """Asks for HTTPS, the port and the certificate. A new installation has HTTPS as the default."""
    before = answers.yes("web", "https")
    use = ask_yes(terminal, "HTTPS only (recommended)?", before or not installed)
    answers.set("web", "https", "yes" if use else "no")
    if use != before and answers.get("web", "port") == ("8443" if before else "8080"):
        answers.set("web", "port", "8443" if use else "8080")
    ask(terminal, answers, "web", "port", "Port")
    if not use:
        answers.certificate = answers.certificate_key = ""
        return
    while True:
        path = terminal.line("  Certificate file (PEM) [%s]: " % (
            'keep your certificate, "self-signed" replaces it' if answers.certificate else "self-signed"))
        try:
            if path == "self-signed":
                answers.certificate = answers.certificate_key = ""
            elif path:
                read_certificate(answers, "", path, terminal.line("  Key file (PEM, without a password): "))
            break
        except InstallError as error:
            terminal.say("    %s" % error)
    while not answers.certificate:
        current = answers.get("web", "certificate-names")
        names = terminal.line("  More names or addresses for the certificate, separated by commas [%s]: " % (current or "none"))
        try:
            if names:
                answers.set("web", "certificate-names", "" if names == "none" else names)
            return
        except InstallError as error:
            terminal.say("    %s" % error)


def ask_users(terminal, answers):
    """Asks for the other users and their roles. An empty line keeps the users, and "none" removes them."""
    while True:
        names = terminal.line("  More users, separated by spaces [%s]: " % (" ".join(answers.users) or "none"))
        try:
            names = list(answers.users) if not names else [] if names == "none" else names.replace(",", " ").split()
            for name in names:
                check_user_name(name)
            check_different_users([answers.get("web", "admin-user")] + names)
            break
        except InstallError as error:
            terminal.say("    %s" % error)
    old, answers.users = {name.lower(): user for name, user in answers.users.items()}, {}
    for name in names:
        user = old.get(name.lower(), {"role": "viewer", "password-file": ""})
        while True:
            role = terminal.line("    Role of %s (%s) [%s]: " % (name, ", ".join(ROLES), user["role"])) or user["role"]
            if role in ROLES:
                break
            terminal.say("    use %s" % " or ".join(ROLES))
        answers.users[name] = dict(user, role=role)


def ask_branding(terminal, answers):
    """Asks for the folder with the branding. An empty line keeps the branding, and "none" removes it."""
    terminal.say("  Your own logo, colors and texts are possible: a folder with branding.yml and its files.")
    while True:
        folder = terminal.line("  Branding folder [%s]: " % ('keep the current branding, "none" removes it' if answers.branding else "none"))
        try:
            if folder:
                answers.branding = {} if folder == "none" else read_branding(os.path.expanduser(folder))
            return
        except InstallError as error:
            terminal.say("    %s" % error)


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
    users = [(answers.get("web", "admin-user"), ADMIN_HASH, "admin")]
    users += [(name, hash_variable(user_password(name)), user["role"]) for name, user in answers.users.items()]
    return "\n".join([
        "# Written by omb-install. Change it with a new run of omb-install install.",
        "omb:",
        "  config:",
        "    source: database",
        "    seed-file: file:/config/application.yml",
        "  ui:",
        "    users:"] + [
        '      - username: "%s"\n        password: "${%s}"\n        roles: [%s]' % user for user in users] + [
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


def version_key(version):
    """The numbers of a version, to compare two versions."""
    if not re.fullmatch(r"[0-9]+(\.[0-9]+)*", version):
        raise InstallError("the version %s is not correct" % version)
    return [int(n) for n in version.split(".")]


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
        return subprocess.run(cmd, input=input, universal_newlines=True, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def pipe(self, cmd, source=None, target=None):
        """Runs a command with a file as input or output. Only root can read the new file."""
        with contextlib.ExitStack() as files:
            stdin = files.enter_context(open(source, "rb")) if source else subprocess.DEVNULL
            stdout = subprocess.DEVNULL
            if target:
                stdout = files.enter_context(os.fdopen(os.open(target, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "wb"))
            result = subprocess.run(cmd, stdin=stdin, stdout=stdout, stderr=subprocess.PIPE)
        result.stderr = result.stderr.decode(errors="replace")
        return result

    def show(self, cmd):
        """Runs a command with its output in the terminal."""
        return subprocess.run(cmd).returncode

    def stream(self, cmd, env, log, on_line):
        """Runs a command, writes its output to a log file and gives each line to on_line."""
        with subprocess.Popen(cmd, env=env, universal_newlines=True, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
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

    def addresses(self):
        """The addresses that this host uses for other networks. The addresses of the container networks are not part of it."""
        found = []
        for family, target in ((socket.AF_INET, "192.0.2.1"), (socket.AF_INET6, "2001:db8::1")):
            with contextlib.suppress(OSError):
                with socket.socket(family, socket.SOCK_DGRAM) as s:
                    # A UDP socket sends nothing here. It only selects the address.
                    s.connect((target, 9))
                    found.append(s.getsockname()[0])
        return found

    def served_certificate(self, port):
        """The certificate that a server on this host shows, or None."""
        try:
            return ssl.get_server_certificate(("127.0.0.1", port))
        except (OSError, ValueError):
            return None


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


def important_lines(text, count=20):
    """The last lines of a log without Java stack traces and without the messages of Podman."""
    noise = r"\s+(at |\.\.\. \d+)|time=|[0-9a-f]{64}$|.* container (died|remove|create|init|start) "
    return [line[:400] for line in text.splitlines() if line.strip() and not re.match(noise, line)][-count:]


class Installer:
    """The commands on the bridge host."""

    databases = ("external", "container")
    kubernetes = False

    def __init__(self, release, system=None, terminal=None, root="/"):
        self.release = release
        self.system = system or System()
        self.terminal = terminal or Terminal()
        self.root = root
        self.state_dir = self.path("var/lib/omb-installer")
        self.log_file = self.path("var/log/omb-installer.log")
        # The files of the old version during an update.
        self.saved_files = os.path.join(self.state_dir, "previous")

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

    def saved_branding(self):
        """The branding files of the last run."""
        files = {}
        for path in glob.glob(self.path(BRANDING + "/*")):
            with open(path, "rb") as f:
                files[os.path.basename(path)] = f.read()
        return files

    def certificate_file(self):
        """The certificate on the host, also without its key, or None."""
        try:
            with open(self.path(CERTIFICATE)) as f:
                text = f.read()
            Certificate(text)
            return text
        except (OSError, InstallError):
            return None

    def current_certificate(self):
        """(certificate, key) of the installation, or None.

        A run that stopped after the certificate and before its key leaves two parts that do not agree.
        """
        text = self.certificate_file()
        try:
            key = self.current_secret(WEB_KEY) if text else None
            if not key:
                return None
            check_key(text, key)
            return text, key
        except (OSError, InstallError):
            return None

    def own_certificate(self):
        """The current certificate and its key, if they come from the user."""
        current = self.current_certificate()
        return current if current and not Certificate(current[0]).by_installer else ("", "")

    def certificate_names(self, answers):
        """The names and addresses for a self-signed certificate."""
        names = [self.system.host_name()] + self.system.addresses() + answers.get("web", "certificate-names").split(",")
        result = []
        for name in map(certificate_name, names):
            if re.fullmatch(CERTIFICATE_NAME, name) and name not in result:
                result.append(name)
        return result

    def web_certificate(self, answers):
        """(certificate, key) without a change of the current self-signed certificate, or None if a new one is necessary."""
        if not answers.yes("web", "https"):
            return "", ""
        if answers.certificate:
            return answers.certificate, answers.certificate_key
        current = self.current_certificate()
        if not current or answers.keep_certificate:
            return current
        info = Certificate(current[0])
        same = info.by_installer and all(info.has_name(name) for name in self.certificate_names(answers))
        return current if same and info.days() >= RENEW_DAYS else None

    def new_certificate(self, names):
        """Makes a self-signed certificate. openssl gives the key to this process and writes it to no file."""
        def is_address(name):
            return ":" in name or re.fullmatch(r"[0-9.]+", name)
        config = "\n".join([
            "[req]", "prompt = no", "distinguished_name = subject", "x509_extensions = extensions",
            "[subject]", "O = " + CERTIFICATE_MAKER, "CN = " + names[0][:64],
            "[extensions]", "basicConstraints = critical, CA:FALSE", "keyUsage = critical, digitalSignature",
            "extendedKeyUsage = serverAuth", "subjectKeyIdentifier = hash", "subjectAltName = @names",
            "[names]"] + ["%s.%d = %s" % ("IP" if is_address(n) else "DNS", i, n) for i, n in enumerate(names, 1)] + [""])
        result = self.system.run(["openssl", "req", "-x509", "-new", "-sha256", "-nodes", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                                  "-days", str(CERTIFICATE_DAYS), "-config", "/dev/stdin", "-keyout", "/dev/stdout", "-out", "/dev/stdout"], input=config)
        blocks = {kind: block for block, kind in re.findall(r"(-----BEGIN ([A-Z ]+)-----.*?-----END \2-----)", result.stdout, re.S)}
        if result.returncode != 0 or set(blocks) != {"CERTIFICATE", "PRIVATE KEY"}:
            raise InstallError("openssl cannot make the certificate: %s" % result.stderr.strip()[-300:])
        check_certificate(blocks["CERTIFICATE"], blocks["PRIVATE KEY"])
        return blocks["CERTIFICATE"], blocks["PRIVATE KEY"]

    def write(self, name, text):
        """Writes a file that only root can read. A crash does not leave half a file."""
        os.makedirs(self.state_dir, mode=0o700, exist_ok=True)
        fd, temporary = tempfile.mkstemp(dir=self.state_dir)
        with os.fdopen(fd, "w") as f:
            f.write(text)
        os.replace(temporary, os.path.join(self.state_dir, name))

    def save(self, answers, status, version=None, obsolete=None):
        """Status "installing" or "updating" stays after a run that did not end.

        "completed" is the last version that became healthy, and "postgres" is the version of its database container.
        "obsolete" has the variables of secrets that a later step or run must remove. None keeps the list.
        """
        version, old = version or self.release.version, self.state()
        completed, postgres = old.get("completed"), old.get("postgres")
        if status == "installed" and version == self.release.version:
            completed, postgres = version, None
        if answers.get("database", "type") == "container":
            postgres = postgres or self.release.images["postgres"]["tag"]
        state = {"version": version, "status": status, "completed": completed,
                 "database": answers.get("database", "type"), "postgres": postgres,
                 "changed": time.strftime("%Y-%m-%dT%H:%M:%S%z")}
        obsolete = old.get("obsolete") if obsolete is None else sorted(obsolete)
        if obsolete:
            state["obsolete"] = obsolete
        self.write("answers.ini", answers.text())
        self.write("state.json", json.dumps(state, indent=2) + "\n")

    def secret_exists(self, variable):
        name = secret_name(hash_variable(variable) or variable)
        return self.podman_has("secret", name) and self.is_usable(variable)

    def is_usable(self, variable):
        """False when the secret of a web UI user is not a hash, but the password of a removed connection."""
        return (not isinstance(variable, UserPassword)
                or bool(re.fullmatch(r"\{pbkdf2@SpringSecurity_v5_8\}[0-9a-f]+", self.current_secret(hash_variable(variable)))))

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

    def known_state(self):
        """The state. Stops for an installation that this installer did not make."""
        state = self.state()
        if not state:
            found = [p for p in ("etc/containers/systemd/omb.container", "etc/systemd/system/omb.service", CONFIG) if os.path.exists(self.path(p))]
            if found:
                raise InstallError("the bridge is installed without this installer (/%s exists). "
                                   "Change it with the Ansible role omb_rhel" % found[0])
        return state

    def refuse_other_version(self, state):
        """The command "install" does not replace a version. That is the task of "update", which makes a dump."""
        old, new = state.get("completed"), self.release.version
        if old and old != new:
            newer = version_key(new) > version_key(old)
            if state["status"] in REMOVED:
                if not newer:
                    raise InstallError("the data on this host is from version %s. Install version %s or later" % (old, old))
            elif newer:
                raise InstallError("version %s is installed. To change to %s, run: omb-install update" % (old, new))
            else:
                raise InstallError("version %s is installed, and this installer has the older version %s" % (old, new))
        self.refuse_other_postgres(state)

    def refuse_other_postgres(self, state):
        """A new major version of PostgreSQL starts with an empty database. The bridge would lose its routes."""
        if state.get("postgres"):
            old, new = (v.split(".")[0] for v in (state["postgres"], self.release.images["postgres"]["tag"]))
            if old != new:
                raise InstallError("the database of this host has PostgreSQL %s, and version %s of the bridge has PostgreSQL %s. "
                                   "The installer cannot convert the database" % (old, self.release.version, new))

    def check_host(self, checks):
        system = self.system
        if not system.is_root():
            raise InstallError("run omb-install with sudo")
        release = self.os_release()
        name = "%s %s" % (SYSTEMS.get(release.get("ID"), release.get("NAME", "unknown system")), release.get("VERSION_ID", ""))
        major, _, minor = release.get("VERSION_ID", "").partition(".")
        if self.is_ubuntu() and release.get("VERSION_ID") == "26.04":
            checks.ok("%s, %s" % (name, system.machine()))
        elif self.is_ubuntu() or release.get("ID") not in SYSTEMS or major not in ("8", "9", "10"):
            checks.error("%s: the installer needs RHEL, Rocky Linux or AlmaLinux, version 8, 9 or 10, or Ubuntu 26.04" % name)
        elif major == "8" and minor != "10":
            checks.error("%s: version 8.10 is necessary, because the bridge needs Podman 4.9" % name)
        elif major == "9" and (not minor.isdigit() or int(minor) < 5):
            checks.error("%s: version 9.5 or later is necessary, because the bridge needs Podman 5" % name)
        else:
            checks.ok("%s, %s" % (name, system.machine()))
        arch = ARCHITECTURES.get(system.machine())
        if not arch:
            checks.error("processor type %s: the images are for x86_64 and aarch64" % system.machine())
        elif self.release.offline and self.release.offline != arch:
            checks.error("this offline archive has %s images, but the host needs %s" % (self.release.offline, arch))
        self.check_packages(checks)
        self.check_access_control(checks)
        if system.memory_mb() < 1800:
            checks.warn("%d MB of memory. 2 GB or more is recommended" % system.memory_mb())
        # The images need about 1 GB, and the offline archive needs the same space again during the load.
        free = system.free_mb(self.path("var/lib/containers"))
        if free < 3000:
            checks.error("%d MB free in /var/lib/containers. 3 GB is necessary" % free)
        else:
            checks.ok("%d GB free in /var/lib/containers" % (free // 1024))

    def os_release(self):
        try:
            with open(self.path("etc/os-release")) as f:
                return dict(re.findall(r'^(\w+)="?([^"\n]*)"?$', f.read(), re.M))
        except FileNotFoundError:
            return {}

    def is_ubuntu(self):
        return self.os_release().get("ID") == "ubuntu"

    def is_version_8(self):
        """RHEL, Rocky Linux or AlmaLinux 8, with Podman 4.9 and Python 3.6."""
        release = self.os_release()
        return release.get("ID") != "ubuntu" and release.get("VERSION_ID", "").split(".")[0] == "8"

    def check_access_control(self, checks):
        """SELinux, or AppArmor on Ubuntu, limits the containers."""
        if self.is_ubuntu():
            try:
                with open(self.path("sys/module/apparmor/parameters/enabled")) as f:
                    on = f.read().strip() == "Y"
            except OSError:
                on = False
            if on:
                checks.ok("AppArmor is on")
            else:
                checks.warn("AppArmor is off. It is recommended")
            return
        try:
            selinux = self.system.run(["getenforce"]).stdout.strip() or "unknown"
        except FileNotFoundError:
            selinux = "unknown"
        if selinux == "Enforcing":
            checks.ok("SELinux enforcing")
        else:
            checks.warn("SELinux is %s. Enforcing is recommended" % selinux.lower())

    def missing_packages(self, answers=None):
        """With answers also openssl, if the installer must make a certificate."""
        extra = ["openssl"] if answers and not self.kubernetes and self.web_certificate(answers) is None else []
        if self.is_ubuntu():
            query = ["dpkg-query", "--show", "--showformat", "${db:Status-Status}"]
            return [p for p in UBUNTU_PACKAGES + extra if self.system.run(query + [p]).stdout.strip() != "installed"]
        packages = PACKAGES_8 if self.is_version_8() else PACKAGES
        return [p for p in packages + extra if self.system.run(["rpm", "-q", p]).returncode != 0]

    def package_available(self, package):
        command = ["apt-cache", "show", "--no-all-versions"] if self.is_ubuntu() else ["dnf", "-q", "list", "--available"]
        return self.system.run(command + [package]).returncode == 0

    def install_packages(self, packages):
        if self.is_ubuntu():
            # A new server often runs its automatic updates at the same time.
            apt = ["env", "DEBIAN_FRONTEND=noninteractive", "apt-get", "-o", "DPkg::Lock::Timeout=300", "-y", "install"]
            if self.system.show(["apt-get", "update"]) != 0:
                self.terminal.say("  WARN  apt-get update failed. The installer uses the package lists of this host")
            return self.system.show(apt + packages) == 0
        return self.system.show(["dnf", "-y", "install"] + packages) == 0

    def check_packages(self, checks):
        missing = self.missing_packages()
        self.check_available(checks, missing)
        if "podman" not in missing:
            version = "".join(self.system.run(["podman", "--version"]).stdout.split()[-1:])
            numbers = re.match(r"(\d+)\.(\d+)", version)
            needed = (4, 9) if self.is_version_8() else (5, 0)
            if not numbers or tuple(int(n) for n in numbers.groups()) < needed:
                checks.error("Podman %s: version %s or later is necessary" % (version, "4.9" if needed[0] == 4 else "5"))
            else:
                checks.ok("Podman " + version)

    def check_available(self, checks, missing):
        for package in missing:
            if not self.package_available(package):
                checks.error("package %s is not installed, and %s" % (
                    package, "apt does not find it. Run apt-get update" if self.is_ubuntu() else "dnf does not find it"))
            else:
                checks.ok("package %s is available (the installer installs it)" % package)

    def bridge_runs(self):
        """Also true while systemd starts a bridge again and again. The bridge then uses its ports."""
        state = self.system.run(["systemctl", "is-active", "omb.service"]).stdout.strip()
        return state in ("active", "activating", "deactivating")

    def check_answers(self, checks, answers, previous=None):
        """Examines the ports, the connections and the branding of the answers."""
        self.check_branding(checks, answers)
        self.check_https(checks, answers)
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

    def check_https(self, checks, answers):
        if not answers.yes("web", "https"):
            return
        found = self.web_certificate(answers)
        if not found and answers.keep_certificate:
            checks.error("the certificate of the web UI or its key is missing, or they do not agree. Run omb-install install of the installed version")
            return
        if not found:
            checks.ok("HTTPS with a new self-signed certificate for " + ", ".join(self.certificate_names(answers)))
            self.check_available(checks, [p for p in self.missing_packages(answers) if p == "openssl"])
            return
        info = Certificate(found[0])
        checks.ok("HTTPS with %s certificate, valid until %s" % ("the self-signed" if info.by_installer else "your", info.until()))
        if answers.certificate:
            if info.days() < 30:
                checks.warn("your certificate is valid for only %d more days" % info.days())
            if not info.has_name(self.system.host_name()):
                checks.warn("your certificate is not for the name %s, but for %s" % (
                    self.system.host_name(), ", ".join(info.names) or "no name"))

    @staticmethod
    def check_branding(checks, answers):
        if answers.branding:
            checks.ok("branding: " + ", ".join(sorted(answers.branding)))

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
        self.stop_after_errors(checks)
        state = self.known_state()
        previous = self.saved_answers()
        if state:
            checks.ok("installed: version %s (%s)" % (state["version"], state["status"]))
        if state.get("completed") and state["status"] not in REMOVED and state["completed"] != self.release.version:
            self.refuse_other_postgres(state)
            self.check_old_images(checks, state)
            checks.ok("to change from version %s to %s, run: omb-install update" % (state["completed"], self.release.version))
        else:
            self.refuse_other_version(state)
        if not answers and previous:
            answers = previous
            answers.certificate, answers.certificate_key = self.own_certificate()
        if answers:
            answers.complete(self.databases)
            self.refuse_other_database(state, answers)
        if not answers:
            answers = Answers({"database": {"type": self.databases[1]}})
            answers.chosen = False
        self.check_answers(checks, answers, previous)
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        self.terminal.say("\nThe %s is correct. Nothing changed." % ("cluster" if self.kubernetes else "host"))

    def stop_after_errors(self, checks):
        """The other checks of a Linux host also work after an error, thus the user sees all errors."""

    def refuse_other_database(self, state, answers):
        if state.get("completed") and state["database"] != answers.get("database", "type"):
            raise InstallError("the installation uses the database type %s. The installer does not change the type, "
                               "because the bridge then forgets the delivered messages and its routes" % state["database"])

    def install(self, answers=None, given=None, yes=False):
        say = self.terminal.say
        say("Open Message Bridge %s - installer\n\nChecks" % self.release.version)
        checks = Checks(say)
        self.check_host(checks)
        state = self.known_state()
        self.refuse_other_version(state)
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        installed = bool(state.get("completed"))
        previous = self.saved_answers()
        interactive = answers is None
        if interactive:
            if not self.terminal.interactive():
                raise InstallError("no terminal for the questions. Use --answers <file> --yes")
            answers = self.saved_answers() or Answers()
            answers.branding = self.saved_branding()
            answers.certificate, answers.certificate_key = self.own_certificate()
            ask_questions(self.terminal, answers, installed, self.kubernetes)
        answers.complete(self.databases)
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
        say("\nAnswers" if self.kubernetes else "\nPorts and connections")
        checks = Checks(say)
        self.check_answers(checks, answers, previous)
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        self.show_plan(answers, given, new_database)
        self.show_user_plan(answers, previous)
        if self.confirmed(yes, "install"):
            self.apply(answers, given, new_database)

    def confirmed(self, yes, command):
        """The last question before the first change."""
        if yes:
            return True
        if not self.terminal.interactive():
            raise InstallError("add --yes to %s without a question. Nothing changed" % command)
        if ask_yes(self.terminal, "Continue?", False):
            return True
        self.terminal.say("Nothing changed.")
        return False

    def show_plan(self, answers, given, new_database):
        say = self.terminal.say
        services = "omb.service"
        if answers.get("database", "type") == "container":
            services = "omb-postgres.service and omb.service"
        say("\nThe installer will do this:")
        missing = self.missing_packages(answers)
        if missing:
            say("  - install with %s: %s" % ("apt" if self.is_ubuntu() else "dnf", ", ".join(missing)))
        say("  - %s the images" % ("load" if self.release.offline else "download"))
        say("  - write /etc/omb/application.yml")
        self.show_https_plan(answers)
        self.show_branding_plan(answers, "/" + BRANDING)
        changed = len(given) + new_database
        say("  - store %d password(s) as Podman secrets" % changed if changed else "  - keep the current passwords")
        say("  - start %s" % services)
        ufw = self.ufw_active()
        if ufw:
            say("  - ufw: let the containers of the bridge connect to other systems")
        if answers.yes("web", "open-firewall") and (ufw or not self.is_ubuntu()):
            say("  - open port %s in %s" % (answers.get("web", "port"), "ufw" if ufw else "firewalld, if firewalld runs"))

    def show_https_plan(self, answers):
        say, current = self.terminal.say, self.current_certificate()
        if not answers.yes("web", "https"):
            say("  - REMOVE HTTPS. The web UI then uses HTTP without encryption" if current else
                "  - use HTTP for the web UI, without encryption")
            return
        if self.web_certificate(answers) is None:
            on_host = self.certificate_file()
            own = on_host and not Certificate(on_host).by_installer
            if own and not current:
                say("  - The key of your certificate is missing or does not agree with it. To keep your certificate, "
                    "stop here and give its two files")
            say("  - %s a self-signed certificate for %s" % ("REPLACE your certificate with" if own else "make",
                                                            ", ".join(self.certificate_names(answers))))
        elif answers.certificate:
            say("  - use your certificate for the web UI")
        say("  - use only HTTPS for the web UI and the API, with no HTTP port")

    def show_branding_plan(self, answers, place):
        if answers.branding:
            self.terminal.say("  - write the branding of the web UI to %s" % place)
        elif self.saved_branding():
            self.terminal.say("  - REMOVE the branding of the web UI, because the answers have no branding folder")

    def show_user_plan(self, answers, previous):
        roles = {name: user["role"] for name, user in answers.users.items()}
        if roles:
            self.terminal.say("  - more users of the web UI: " + ", ".join("%s (%s)" % user for user in roles.items()))
        kept = {name.lower() for name in roles}
        removed = [name for name in previous.users if name.lower() not in kept] if previous else []
        if removed:
            self.terminal.say("  - REMOVE these users of the web UI, because the answers do not have them: " + ", ".join(removed))

    def web_hash(self, variable, password):
        """The current hash if it is the hash of this password. A new salt changes the secret and restarts the bridge."""
        try:
            current = self.current_secret(variable)
            salt = bytes.fromhex(current.split("}")[-1])[:16]
        except (InstallError, OSError, ValueError):
            return password_hash(password)
        return current if password_hash(password, salt) == current else password_hash(password)

    def secrets(self, answers, given, new_database):
        """All secrets for the role: the given passwords, and the current values of the others."""
        values = {}
        for name in password_names(answers):
            variable = hash_variable(name)
            if variable:
                values[variable] = self.web_hash(variable, given[name]) if name in given else self.current_secret(variable)
            else:
                values[name] = given[name] if name in given else self.current_secret(name)
        if answers.get("database", "type") == "container":
            values["DB_PASSWORD"] = secrets.token_urlsafe(32) if new_database else self.current_secret("DB_PASSWORD")
        database = values.pop("DB_PASSWORD", None)
        return {"secrets": values, "database_password": database}

    def apply(self, answers, given, new_database):
        say = self.terminal.say
        say("\nInstallation")
        packages = self.missing_packages(answers)
        if packages and not self.install_packages(packages):
            raise InstallError("%s cannot install %s" % ("apt" if self.is_ubuntu() else "dnf", ", ".join(packages)))
        images = self.release.references(answers)
        self.fetch_images(answers, images)
        # Read the current secrets before the first change of the bridge.
        passwords = self.secrets(answers, given, new_database)
        certificate = self.web_certificate(answers) or self.new_certificate(self.certificate_names(answers))
        previous = self.saved_answers()
        obsolete = set(self.state().get("obsolete", [])) | set(self.variables(previous) if previous else [])
        obsolete -= set(self.variables(answers))
        variables = role_variables(answers, images)
        # An earlier run possibly wrote the files, but did not restart the bridge. Then the role sees no change.
        variables["omb_restart"] = self.state().get("status") in ("installing", "updating")
        self.save(answers, "installing", obsolete=obsolete)
        self.run_role(variables, passwords, answers.branding, certificate)
        if previous:
            self.close_ports(self.open_ports(previous) - self.open_ports(answers))
            self.delete_ufw_rules(self.container_ports(previous) - self.container_ports(answers))
        for variable in sorted(obsolete):
            self.remove("secret", secret_name(variable))
        self.save(answers, "installed", obsolete=())
        self.show_result(answers)
        say("Add the routes in the web UI under Configuration.")

    def show_result(self, answers):
        say = self.terminal.say
        say("  OK    omb.service is healthy")
        port = answers.get("web", "management-port")
        if self.system.http_status("http://%s:%s/actuator/health/readiness" % (self.local_address(answers), port)) != 200:
            say("  WARN  The bridge runs, but a connection is not ready. Look at the overview in the web UI.")
        say("\nWeb UI: %s (user %s)" % (self.web_address(answers), answers.get("web", "admin-user")))
        current = self.current_certificate() if answers.yes("web", "https") else None
        if not current:
            return
        info = Certificate(current[0])
        served = self.system.served_certificate(int(answers.get("web", "port")))
        if not served or Certificate(served).der != info.der:
            say("  WARN  The web UI does not show the certificate /%s. Look at journalctl -u omb." % CERTIFICATE)
        if info.by_installer:
            say("  The certificate is self-signed. A browser shows a warning until you import /%s." % CERTIFICATE)
            say("  Its SHA-256 fingerprint: " + info.fingerprint())
        self.show_expiry(info)

    def web_address(self, answers):
        return "%s://%s:%s" % ("https" if answers.yes("web", "https") else "http", self.system.host_name(), answers.get("web", "port"))

    def show_expiry(self, info):
        """The last days of the certificate. "install" makes a new self-signed certificate."""
        if info.days() < (RENEW_DAYS if info.by_installer else 30):
            self.terminal.say("  WARN  The certificate is valid until %s. To renew it, run: omb-install install%s" % (
                info.until(), "" if info.by_installer else " with the new certificate"))

    @staticmethod
    def variables(answers):
        """The variables with a Podman secret, without the database password."""
        names = [hash_variable(n) or n for n in password_names(answers)]
        return [n for n in names if n != "DB_PASSWORD"]

    @staticmethod
    def open_ports(answers):
        """The ports that the role opens in firewalld."""
        if not answers.yes("web", "open-firewall"):
            return set()
        local = answers.get("web", "management-address") == "127.0.0.1"
        return {answers.get("web", key) for key in (("port",) if local else ("port", "management-port"))}

    def close_ports(self, ports):
        """The role opens the ports, but it does not know the ports of the last run."""
        try:
            if not ports or self.system.run(["firewall-cmd", "--state"]).returncode != 0:
                return
        except FileNotFoundError:
            return
        for port in sorted(ports):
            self.system.run(["firewall-cmd", "--remove-port=%s/tcp" % port])
            self.system.run(["firewall-cmd", "--permanent", "--remove-port=%s/tcp" % port])

    def ufw_active(self):
        try:
            return "Status: active" in self.system.run(["ufw", "status"], env={"PATH": "/usr/sbin:/usr/bin", "LC_ALL": "C"}).stdout
        except FileNotFoundError:
            return False

    @staticmethod
    def container_ports(answers):
        """The ports in the container that the role opens in ufw."""
        if not answers.yes("web", "open-firewall"):
            return set()
        return {"8080"} if answers.get("web", "management-address") == "127.0.0.1" else {"8080", "8081"}

    def delete_ufw_rules(self, ports=None):
        """Deletes the rules with the comment of the role: all of them, or those of some container ports."""
        try:
            rules = self.system.run(["ufw", "show", "added"]).stdout.splitlines()
        except FileNotFoundError:
            return
        for rule in rules:
            words = shlex.split(rule) if rule.startswith("ufw ") else []
            if words[-2:] != ["comment", UFW_COMMENT]:
                continue
            words = words[1:-2]
            if ports is not None and not ("proto" in words and words[words.index("port") + 1] in ports):
                continue
            words.insert(1 if words[0] == "route" else 0, "delete")
            self.system.run(["ufw", "--force"] + words)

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

    def run_role(self, variables, passwords, branding, certificate, command="install"):
        """Runs the role omb_rhel on this host. The passwords go only through the environment of the process."""
        variables["omb_web_certificate"], key = certificate
        passwords = dict(passwords, web_certificate_key=key)
        with tempfile.TemporaryDirectory(prefix="omb-installer-") as work:
            if self.is_version_8():
                # Ansible runs with a later Python that does not have the modules for firewalld and SELinux.
                variables["ansible_python_interpreter"] = "/usr/libexec/platform-python"
            variables["omb_branding_files"] = []
            for name, content in sorted(branding.items()):
                path = os.path.join(work, "branding-" + name)
                with open(path, "wb") as f:
                    f.write(content)
                variables["omb_branding_files"].append({"src": path, "dest": name})
            vars_file = os.path.join(work, "vars.json")
            with open(vars_file, "w") as f:
                json.dump(variables, f)
            env = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "HOME": "/root", "LC_ALL": "C.UTF-8",
                   "PYTHONDONTWRITEBYTECODE": "1", "ANSIBLE_HOME": work, "ANSIBLE_LOCAL_TEMP": work,
                   "ANSIBLE_REMOTE_TEMP": work, "ANSIBLE_PIPELINING": "True", "ANSIBLE_CONFIG": os.path.join(self.release.folder, "ansible.cfg"),
                   "ANSIBLE_COLLECTIONS_PATH": self.release.folder,
                   "OMB_INSTALLER_PASSWORDS": json.dumps(passwords)}
            cmd = ["/usr/bin/ansible-playbook", "-i", "localhost,", "-c", "local",
                   os.path.join(self.release.folder, "playbook.yml"), "-e", "@" + vars_file]
            fd = os.open(self.log_file, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "a") as log:
                log.write("\n=== %s %s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), command, self.release.version))
                code = self.system.stream(cmd, env, log, self.progress)
            if code != 0:
                self.show_failure()
                if command == "install":
                    raise InstallError("the installation failed (log: /var/log/omb-installer.log). Correct the cause and "
                                       "run omb-install install again")
                raise InstallError("the Ansible role failed (log: /var/log/omb-installer.log)")

    def progress(self, line):
        match = re.match(r"TASK \[(?:[\w.]+ : )?(.+?)\] \*", line)
        # The installer installed the packages before, so the role skips this task.
        if match and not match.group(1).startswith(("Gathering Facts", "Install Podman")):
            self.terminal.say("  ...   " + match.group(1))

    def show_failure(self):
        say = self.terminal.say
        with open(self.log_file) as f:
            for line in f.read().splitlines()[-25:]:
                say("  | " + line)
        journal = self.system.run(["journalctl", "-u", "omb.service", "-n", "400", "--no-pager", "-o", "cat"]).stdout
        lines = important_lines(journal)
        if lines:
            say("\nLast lines of the bridge (journalctl -u omb):")
            for line in lines:
                say("  | " + line)

    # Update

    def current_files(self):
        """The files of the role that exist: path below the root folder."""
        names = [CONFIG] + [os.path.relpath(p, self.root) for u in UNITS + [BRANDING + "/*"] for p in glob.glob(self.path(u))]
        return sorted(n for n in names if os.path.isfile(self.path(n)))

    def save_files(self):
        """Copies the files of the installed version. A crash does not leave half a copy with the final name."""
        temporary = self.saved_files + ".new"
        shutil.rmtree(temporary, ignore_errors=True)
        for name in self.current_files():
            os.makedirs(os.path.dirname(os.path.join(temporary, name)), mode=0o700, exist_ok=True)
            shutil.copyfile(self.path(name), os.path.join(temporary, name))
        shutil.rmtree(self.saved_files, ignore_errors=True)
        os.rename(temporary, self.saved_files)

    def restore_files(self):
        saved = [os.path.relpath(os.path.join(folder, f), self.saved_files)
                 for folder, _, files in os.walk(self.saved_files) for f in files]
        for name in self.current_files():
            if name not in saved:
                os.remove(self.path(name))
        for name in saved:
            os.makedirs(os.path.dirname(self.path(name)), exist_ok=True)
            shutil.copyfile(os.path.join(self.saved_files, name), self.path(name))
            os.chmod(self.path(name), 0o644)

    def unit_images(self, root):
        """The images in the units of the bridge and its database."""
        images = {}
        for key, name in (("bridge", "etc/containers/systemd/omb.container"), ("bridge", "etc/systemd/system/omb.service"),
                          ("postgres", "etc/containers/systemd/omb-postgres.container"),
                          ("postgres", "etc/systemd/system/omb-postgres.service")):
            with contextlib.suppress(FileNotFoundError):
                with open(os.path.join(root, name)) as f:
                    images.update({key: i for i in re.findall(r"(?m)^Image=(\S+)$", f.read())})
        return images

    def interrupted(self, state):
        """True after an update that did not end. The files of the old version are then in saved_files."""
        return state["status"] == "updating" and os.path.isdir(self.saved_files)

    def check_old_images(self, checks, state):
        """Without the images of the installed version, the installer cannot go back."""
        for image in self.unit_images(self.saved_files if self.interrupted(state) else self.root).values():
            if not self.podman_has("image", image):
                checks.error("the image of the installed version is not on the host. Run: podman pull " + image)

    def update(self, yes=False, allow_older=False):
        say = self.terminal.say
        say("Open Message Bridge %s - installer\n\nChecks" % self.release.version)
        checks = Checks(say)
        self.check_host(checks)
        state, answers = self.known_state(), self.saved_answers()
        old, new = state.get("completed"), self.release.version
        if not old or not answers or state["status"] in REMOVED:
            raise InstallError("there is no installation to update. Run: omb-install install")
        if old == new and state["status"] == "installed":
            say("\nVersion %s is already installed. Nothing changed." % new)
            return
        if version_key(new) < version_key(old) and not allow_older:
            raise InstallError("version %s is installed, and this installer has the older version %s. Read the release notes. "
                               "To install the older version, add --allow-older" % (old, new))
        self.refuse_other_postgres(state)
        answers.complete(self.databases)
        answers.branding = self.saved_branding()
        answers.keep_certificate = True
        if state["status"] != "installed":
            checks.warn("the last run did not end (%s)" % state["status"])
        self.check_old_images(checks, state)
        self.check_answers(checks, answers, answers)
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)
        self.show_update_plan(answers, old)
        if self.confirmed(yes, "update"):
            self.apply_update(state, answers, old)

    def show_update_plan(self, answers, old):
        say, new = self.terminal.say, self.release.version
        container = answers.get("database", "type") == "container"
        say("\nThe installer will do this:")
        say("  - %s the images of version %s" % ("load" if self.release.offline else "download", new))
        say("  - stop the bridge. The messages wait in the message systems")
        if container:
            say("  - dump the database to /%s" % BACKUP)
        say("  - install version %s with the current settings and passwords" % new)
        say("  - go back to version %s if version %s does not become healthy" % (old, new))
        if not container:
            say("The installer makes no dump of the external database. Make a backup of it first.")

    def apply_update(self, state, answers, old):
        say, new = self.terminal.say, self.release.version
        say("\nUpdate from %s to %s" % (old, new))
        images = self.release.references(answers)
        self.fetch_images(answers, images)
        passwords = self.secrets(answers, {}, False)
        certificate = self.web_certificate(answers)
        if not self.interrupted(state):
            self.save_files()
        self.save(answers, "updating")
        dump = ""
        try:
            say("  ...   Stop the bridge")
            self.command(["systemctl", "stop", "omb.service"], "cannot stop the bridge")
            if answers.get("database", "type") == "container":
                dump = self.dump(old)
                say("  OK    database dump: /" + dump)
            self.run_role(role_variables(answers, images), passwords, answers.branding, certificate, "update")
            self.save(answers, "installed")
        except (InstallError, KeyboardInterrupt, OSError) as error:
            reason = "stopped" if isinstance(error, KeyboardInterrupt) else str(error)
            with ignored_signals():
                self.go_back(answers, old, "the update to %s failed: %s" % (new, reason))
        self.show_result(answers)
        say("Version %s is installed. The images of version %s stay on the host." % (new, old))

    def command(self, cmd, message):
        result = self.system.run(cmd)
        if result.returncode != 0:
            raise InstallError("%s: %s" % (message, result.stderr.strip()))

    def dump(self, old):
        """Dumps the database. The bridge is stopped, thus the dump knows each delivered message."""
        self.command(["systemctl", "start", "omb-postgres.service"], "the database does not start")
        os.makedirs(self.path(BACKUP), mode=0o700, exist_ok=True)
        # The daily dump deletes only old files with the name omb-*.dump.
        name = "%s/before-update-from-%s-to-%s-%s.dump" % (BACKUP, old, self.release.version, time.strftime("%Y%m%d-%H%M%S"))
        path = self.path(name)
        for cmd, files in ((["podman", "exec", "omb-postgres", "pg_dump", "-U", "omb", "-d", "omb", "--format=custom"],
                            {"target": path}),
                           (["podman", "exec", "-i", "omb-postgres", "pg_restore", "--list"], {"source": path})):
            result = self.system.pipe(cmd, **files)
            if result.returncode != 0:
                with contextlib.suppress(FileNotFoundError):
                    os.remove(path)
                raise InstallError("the database dump failed: %s" % result.stderr.strip())
        return name

    def go_back(self, answers, old, reason):
        """Starts the old version with its own files. It does not restore the dump.

        An old dump does not know the messages that the bridge delivered later, thus duplicates would be possible.
        """
        say = self.terminal.say
        say("\nGo back to version %s" % old)
        for service in ("omb.service", "omb-postgres.service"):
            self.system.run(["systemctl", "stop", service])
            self.system.run(["systemctl", "reset-failed", service])
        try:
            self.restore_files()
            self.command(["systemctl", "daemon-reload"], "systemd cannot read the units")
            self.command(["systemctl", "start", "omb.service"], "systemd reports")
        except (InstallError, OSError) as error:
            raise InstallError("%s. Version %s does not start: %s. Look at journalctl -u omb, correct the cause and run "
                               "omb-install update again" % (reason, old, error))
        self.save(answers, "installed", old)
        say("  OK    omb.service is healthy")
        raise InstallError("%s. Version %s runs again" % (reason, old))

    # Uninstall

    def remove(self, kind, name, *options):
        """Removes a Podman object that exists."""
        if self.podman_has(kind, name):
            self.command(["podman", kind, "rm"] + list(options) + [name], "cannot remove the Podman %s %s" % (kind, name))

    def uninstall(self, yes=False, delete_data=False):
        say = self.terminal.say
        if not self.system.is_root():
            raise InstallError("run omb-install with sudo")
        state, answers = self.known_state(), self.saved_answers()
        if not state or not answers:
            raise InstallError("the installer has installed nothing on this host")
        if delete_data and not self.terminal.interactive():
            raise InstallError("--delete-data needs a terminal for the second confirmation")
        container = answers.get("database", "type") == "container"
        folders = ["etc/omb", "var/lib/omb", "var/lib/omb-installer", "var/log/omb-installer.log"]
        say("Open Message Bridge %s (%s)\n\nThe installer will do this:" % (state["version"], state["status"]))
        say("  - stop and remove the services, the containers and the images of the bridge")
        say("  - remove the passwords%s from Podman" % (" (not the database password)" if container and not delete_data else ""))
        say("  - close the ports of the bridge in the firewall (firewalld or ufw)")
        if delete_data:
            say("  - DELETE " + ("the database with the routes and the memory of delivered messages (volume omb-postgres)"
                                 if container else "the files of the bridge"))
            say("  - DELETE the configuration, the certificates, the dumps and the log:")
            for name in folders:
                say("      /" + name)
        else:
            say("Not removed: /etc/omb, /var/lib/omb and /var/lib/omb-installer%s."
                % (", and the database in the volume omb-postgres" if container else ""))
        if not container:
            say("The external database stays.")
        say("Podman and the other packages stay.")
        if not self.confirmed(yes, "uninstall"):
            return
        if delete_data and not confirm_deletion(self.terminal):
            say("Nothing changed.")
            return
        try:
            self.apply_uninstall(answers, delete_data, container, folders)
        except (InstallError, OSError) as error:
            raise InstallError("%s. Correct the cause and run omb-install uninstall again" % error)

    def apply_uninstall(self, answers, delete_data, container, folders):
        say, version = self.terminal.say, self.state()["version"]
        self.save(answers, "uninstalling", version)
        say("\n  ...   Stop the services")
        self.system.run(["systemctl", "disable", "--now", "omb-postgres-backup.timer"])
        services = ["omb.service", "omb-postgres-backup.service", "omb-postgres.service"]
        for service in services + ["omb-postgres-volume.service", "omb-network.service"]:
            self.system.run(["systemctl", "stop", service])
        if self.bridge_runs():
            raise InstallError("the bridge does not stop")
        say("  ...   Remove the containers, the images and the passwords")
        # After an update, the images of the version before are still on the host.
        images = [self.unit_images(folder) for folder in (self.root, self.saved_files)]
        for name in ("omb", "omb-postgres"):
            self.remove("container", name, "--force")
        self.remove("network", "omb")
        self.remove_images(images)
        for variable in self.variables(answers) + self.state().get("obsolete", []) + [WEB_KEY]:
            self.remove("secret", secret_name(variable))
        for service in ("omb.service", "omb-postgres.service"):
            # Only version 8 has these files. systemd generates the services of Quadlet.
            if os.path.exists(self.path("etc/systemd/system/" + service)):
                self.system.run(["systemctl", "disable", service])
        if delete_data or not container:
            self.remove("secret", secret_name("DB_PASSWORD"))
        for name in self.current_files():
            # The configuration and the branding are data of the user.
            if not name.startswith("etc/omb/"):
                os.remove(self.path(name))
        self.command(["systemctl", "daemon-reload"], "systemd cannot read the units")
        for service in services:
            self.system.run(["systemctl", "reset-failed", service])
        self.close_ports(self.open_ports(answers))
        self.delete_ufw_rules()
        if not delete_data:
            self.save(answers, "uninstalled", version, obsolete=())
            say("  OK    the bridge is removed\n\nThe data is still on this host. To use it again, run omb-install install.")
            return
        say("  ...   Delete the data")
        self.remove("volume", "omb-postgres")
        # The state is in the third folder. After a failure before it, the command can run again.
        for name in folders:
            if os.path.isdir(self.path(name)):
                shutil.rmtree(self.path(name))
            elif os.path.exists(self.path(name)):
                os.remove(self.path(name))
        say("  OK    the bridge and its data are removed")

    def remove_images(self, images):
        """Removes all versions of the bridge image, and the PostgreSQL images of the units. An image in use stays."""
        names = {re.sub(r":[^:/@]+(@.*)?$", "", i["bridge"]) for i in images if "bridge" in i}
        listed = self.system.run(["podman", "images", "--no-trunc", "--format", "{{.ID}} {{.Repository}}"]).stdout
        ids = {line.split()[0] for line in listed.splitlines() if line.split()[1] in names}
        for image in {i["postgres"] for i in images if "postgres" in i}:
            ids.update(self.system.run(["podman", "image", "inspect", "--format", "{{.Id}}", image]).stdout.split())
        for image in sorted(ids):
            used = self.system.run(["podman", "ps", "--all", "--quiet", "--filter", "ancestor=" + image]).stdout.strip()
            if not used:
                self.command(["podman", "rmi", "--force", image], "cannot remove the image " + image)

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
        if state["status"] in REMOVED:
            say("The bridge is removed. The data of version %s is still on this host." % state["version"])
            return False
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
        say("Web UI     " + self.web_address(answers))
        if answers.yes("web", "https"):
            current = self.current_certificate()
            info = Certificate(current[0]) if current else None
            say("HTTPS      %s" % ("%s certificate, valid until %s" % ("self-signed" if info.by_installer else "your", info.until())
                                   if info else "the certificate or its key is missing, or they do not agree"))
            if info:
                self.show_expiry(info)
        if answers.get("database", "type") == "container":
            dumps = sorted(glob.glob(self.path(BACKUP + "/*.dump")), key=os.path.getmtime)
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

    def archive(self, target, images, extra=None):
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
                if name in SHIPPED and (images or name != "images"):
                    tar.add(os.path.join(self.release.folder, name), arcname=name, filter=clean)
            for name, content in sorted((extra or {}).items()):
                info = tarfile.TarInfo(name)
                info.size, info.mode = len(content), 0o600
                tar.addfile(info, io.BytesIO(content))

    def execute(self, command, answers=None, passwords=None, yes=False, options=()):
        """Gives the exit code of the installer on the host."""
        with tempfile.TemporaryDirectory(prefix="omb-", dir="/tmp") as local:
            self.socket = os.path.join(local, "s")
            self.terminal.say("Copy the installer to %s" % self.target)
            extra = {}
            if answers:
                extra.update({"branding/" + name: content for name, content in answers.branding.items()})
                if answers.certificate:
                    extra["certificate/web.crt"] = answers.certificate.encode()
                    # The key goes with the passwords through the encrypted input of ssh.
                    passwords = dict(passwords or {}, **{WEB_KEY: answers.certificate_key})
            folder = self.copy(command in ("install", "update"), extra)
            try:
                return self.start(folder, " ".join([command] + list(options)), answers, passwords, yes)
            finally:
                self.run(self.ssh("-o", "LogLevel=ERROR") + ["rm -rf -- " + folder])
                self.run(self.ssh("-O", "exit"), stderr=subprocess.DEVNULL)

    def copy(self, images, extra=None):
        # A minimal RHEL system has no tar, but always Python. In version 8, only the system knows this Python. Without "-W ignore", Python 3.12 shows a warning about filters.
        unpack = "import sys, tarfile; tarfile.open(fileobj=sys.stdin.buffer, mode='r|').extractall(sys.argv[1])"
        remote = ("umask 077 && d=$(mktemp -d /var/tmp/omb-installer.XXXXXXXX) && "
                  "p=$(command -v python3 || echo /usr/libexec/platform-python) && if $p -W ignore -c \"%s\" $d; then echo $d; else rm -rf -- $d; exit 1; fi" % unpack)
        with tempfile.TemporaryFile() as stream:
            self.archive(stream, images, extra)
            stream.seek(0)
            result = self.run(self.ssh() + [remote], stdin=stream, stdout=subprocess.PIPE)
        folder = (result.stdout or b"").decode().strip()
        if result.returncode != 0 or not re.fullmatch(r"/var/tmp/omb-installer\.[A-Za-z0-9]{8}", folder):
            raise InstallError("cannot copy the installer to %s" % self.target)
        return folder

    def start(self, folder, command, answers, passwords, yes):
        # /var/tmp can have the mount option noexec, thus sh starts the installer.
        program = "sh %s/omb-install %s" % (folder, command)
        if answers is not None:
            text = answers.text("branding" if answers.branding else "", "certificate/web.crt" if answers.certificate else "").encode()
            result = self.run(self.ssh() + ["umask 077 && cat > %s/answers.ini" % folder], input=text)
            if result.returncode != 0:
                raise InstallError("cannot copy the answers to %s" % self.target)
            program += " --answers %s/answers.ini" % folder
        if not yes:
            return self.run(self.ssh("-t") + ["sudo " + program]).returncode
        # Without questions: the passwords go through the encrypted input of ssh, not through a file or a command line.
        sudo, first = "sudo -n", ""
        if self.run(self.ssh() + ["sudo -n true"], stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0:
            if not self.terminal.interactive():
                raise InstallError("sudo on %s needs a password, and there is no terminal to ask for it" % self.target)
            sudo, first = "sudo -S -p ''", self.terminal.secret("Password of sudo on %s: " % self.target) + "\n"
        program, data = "%s %s --yes" % (sudo, program), first
        if answers is not None:
            program += " --passwords-stdin"
            data += json.dumps(passwords or {}) + "\n"
        return self.run(self.ssh() + [program], input=data.encode()).returncode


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


@contextlib.contextmanager
def handled_signals(numbers, handler):
    old = {number: signal.signal(number, handler) for number in numbers}
    try:
        yield
    finally:
        for number, previous in old.items():
            signal.signal(number, previous)


def ignored_signals():
    """The way back to the old version must not stop in the middle. The started commands also ignore the signals."""
    return handled_signals((signal.SIGINT, signal.SIGHUP, signal.SIGTERM), signal.SIG_IGN)


def stopped(number, frame):
    raise InstallError("stopped by the signal " + signal.Signals(number).name)


def arguments(argv):
    parser = argparse.ArgumentParser(prog="omb-install", description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    remote = argparse.ArgumentParser(add_help=False)
    remote.add_argument("--host", help="run on this bridge host over SSH")
    remote.add_argument("--user", help="SSH user (default: from the SSH configuration)")
    remote.add_argument("--port", type=int, help="SSH port (default: from the SSH configuration)")
    sub = parser.add_subparsers(dest="command")
    # Python 3.6 does not have this argument.
    sub.required = True
    p = sub.add_parser("check", parents=[remote], help="examine the host, change nothing")
    p.add_argument("--answers", help="also examine the connections of this answer file")
    p = sub.add_parser("install", parents=[remote], help="install the bridge, or change its settings")
    p.add_argument("--answers", help="answer file, instead of the questions")
    p.add_argument("--yes", action="store_true", help="install without the last question")
    p.add_argument("--passwords-stdin", action="store_true", help=argparse.SUPPRESS)
    p = sub.add_parser("update", parents=[remote], help="update the bridge to the version of this archive")
    p.add_argument("--yes", action="store_true", help="update without a question")
    p.add_argument("--allow-older", action="store_true", help="also install an older version")
    sub.add_parser("status", parents=[remote], help="show the installation")
    p = sub.add_parser("uninstall", parents=[remote], help="remove the bridge")
    p.add_argument("--yes", action="store_true", help="remove the bridge without a question")
    p.add_argument("--delete-data", action="store_true", help="also delete the database, the configuration and the dumps")
    for command in sub.choices.values():
        group = command.add_argument_group("Kubernetes")
        group.add_argument("--kubernetes", action="store_true", help="install on Kubernetes with helm and kubectl")
        group.add_argument("--context", help="context of kubectl (default: the current context)")
        group.add_argument("--namespace", default="omb", help="default: omb")
        group.add_argument("--release", default="omb", help="name of the Helm release (default: omb)")
        group.add_argument("--wait-minutes", type=int, default=10, help="time for the start of the bridge (default: 10)")
    args = parser.parse_args(argv)
    if args.kubernetes and args.host:
        parser.error("--kubernetes runs on this computer. Do not use --host with it")
    if not args.kubernetes and (args.context, args.namespace, args.release, args.wait_minutes) != (None, "omb", "omb", 10):
        parser.error("--context, --namespace, --release and --wait-minutes need --kubernetes")
    if not args.host and (args.user or args.port):
        parser.error("--user and --port need --host")
    if args.command == "install" and args.yes and not args.answers:
        parser.error("--yes needs --answers")
    if args.command == "uninstall" and args.yes and args.delete_data:
        parser.error("--delete-data always asks for a confirmation. Do not use --yes with it")
    if args.command == "install" and args.host and args.answers and not args.yes:
        parser.error("over SSH, --answers needs --yes. To see the result of the checks first, run: check --answers")
    return args


def read_answers(path):
    try:
        with open(path) as f:
            answers = Answers.parse(f.read(), path)
    except (OSError, UnicodeDecodeError) as error:
        raise InstallError("cannot read the answer file: %s" % error)
    base, folder = os.path.dirname(os.path.abspath(path)), answers.get("branding", "folder")
    if folder:
        answers.branding = read_branding(os.path.join(base, os.path.expanduser(folder)))
    certificate, key = answers.get("web", "certificate"), answers.get("web", "certificate-key")
    if certificate and key:
        read_certificate(answers, base, certificate, key)
    return answers


def run(installer, args, answers, given):
    if args.command == "check":
        installer.check(answers)
    elif args.command == "update":
        # A closed SSH connection sends SIGHUP. The update then goes back to the old version.
        with handled_signals((signal.SIGHUP, signal.SIGTERM), stopped):
            installer.update(args.yes, args.allow_older)
    elif args.command == "uninstall":
        installer.uninstall(args.yes, args.delete_data)
    else:
        installer.install(answers, given, args.yes)


def main(argv=None):
    args = arguments(argv)
    try:
        release = Release()
        answers = read_answers(args.answers) if getattr(args, "answers", None) else None
        given = {}
        if args.command == "install" and answers:
            answers.complete(("external", "cloudnativepg") if args.kubernetes else Installer.databases)
            if args.passwords_stdin:
                given = json.loads(sys.stdin.readline())
                if answers.certificate and given.get(WEB_KEY):
                    answers.certificate_key = given[WEB_KEY]
                    check_certificate(answers.certificate, answers.certificate_key)
                given.pop(WEB_KEY, None)
            elif answers.get("web", "certificate-key") == KEY_FOLLOWS:
                raise InstallError("[web] certificate-key: give the path of a file")
            else:
                given = given_passwords(answers, os.path.dirname(os.path.abspath(args.answers)), os.environ)
        if args.host:
            return Remote(release, args.host, args.user, args.port).execute(
                args.command, answers, given, getattr(args, "yes", False),
                ["--" + o.replace("_", "-") for o in ("allow_older", "delete_data") if getattr(args, o, False)])
        if args.kubernetes:
            import omb_install_kubernetes
            installer = omb_install_kubernetes.KubernetesInstaller(
                release, args.context, args.namespace, args.release, args.wait_minutes)
            if args.command == "status":
                return 0 if installer.status() else 1
            run(installer, args, answers, given)
            return 0
        installer = Installer(release)
        if args.command == "status":
            return 0 if installer.status() else 1
        if not installer.system.is_root():
            raise InstallError("run omb-install with sudo")
        with lock():
            run(installer, args, answers, given)
    except InstallError as error:
        print("ERROR: %s" % error, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nstopped", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    # omb_install_kubernetes imports this module by its name. Without this import, two classes InstallError exist.
    import omb_install
    sys.exit(omb_install.main())
