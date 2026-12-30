"""Unit tests of the installer omb-install (T-282 to T-290, T-299 to T-301, T-322, T-323, T-333, T-334 and T-381 to T-384 in docs/testing/test-catalog.md).

The tests use a fake bridge host. The code of the installer runs with Python 3.6. The tests need Python 3.9 or later, but no SSH, Podman or Ansible.
Run with: python3 -m unittest discover -s deploy/installer/tests
"""
import ast
import contextlib
import glob
import hashlib
import io
import json
import os
import re
import shutil
import socket
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from unittest import mock

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))

import omb_install  # noqa: E402
from omb_install import Answers, InstallError  # noqa: E402

DIGEST = "sha256:" + "a" * 64
UBUNTU = 'NAME="Ubuntu"\nID=ubuntu\nID_LIKE=debian\nVERSION_ID="26.04"\n'
ROCKY = 'NAME="Rocky Linux"\nID="rocky"\nVERSION_ID="9.9"\n'
CONTAINER = {"database": {"type": "container"}}


class Result:
    def __init__(self, returncode=0, stdout="", stderr=""):
        self.returncode, self.stdout, self.stderr = returncode, stdout, stderr


class FakeTerminal:
    """Gives prepared answers and records the text."""

    def __init__(self, lines=(), passwords=(), interactive=True):
        self.lines, self.passwords, self.tty, self.text = list(lines), list(passwords), interactive, []

    def say(self, text=""):
        self.text.append(text)

    def interactive(self):
        return self.tty

    def line(self, prompt):
        self.text.append(prompt)
        return self.lines.pop(0)

    def secret(self, prompt):
        self.text.append(prompt)
        return self.passwords.pop(0)

    def output(self):
        return "\n".join(self.text)


class FakeSystem:
    """A Rocky Linux 9 host. Podman secrets, packages, ports and connections are Python values."""

    def __init__(self, folder):
        self.folder = folder
        self.stopped, self.broken, self.dump_code, self.dump_data = [], set(), 0, b"PGDMP data"
        self.looping = False
        self.networks, self.containers, self.on_role = set(), set(), None
        self.root, self.arch, self.memory, self.free = True, "x86_64", 4096, 20000
        self.packages, self.available = {"podman", "container-selinux", "ansible-core"}, True
        self.podman_version, self.selinux = "5.8.2", "Enforcing"
        self.stored, self.volumes, self.images = {}, set(), set()
        self.busy, self.unreachable, self.active = set(), set(), False
        self.http = {"liveness": 200, "readiness": 200}
        self.role_code, self.calls, self.roles = 0, [], []
        # None: the program is not installed. False: ufw is not active.
        self.ufw, self.ufw_rules = None, []
        self.address, self.served, self.ports = ["10.1.2.3", "2001:db8::7"], "", set()

    def run(self, cmd, input=None, env=None):
        self.calls.append(cmd)
        text = " ".join(cmd)
        if cmd[0] == "openssl":
            # The real program makes the certificate.
            return subprocess.run(cmd, input=input, universal_newlines=True, capture_output=True)
        if cmd[:2] == ["rpm", "-q"]:
            return Result(0 if cmd[2] in self.packages else 1)
        if cmd[0] in ("dnf", "apt-cache"):
            return Result(0 if self.available else 1)
        if cmd[0] == "dpkg-query":
            return Result(stdout="installed" if cmd[-1] in self.packages else "")
        if text == "ufw status":
            if self.ufw is None:
                raise FileNotFoundError("ufw")
            return Result(stdout="Status: active\n" if self.ufw else "Status: inactive\n")
        if text == "ufw show added":
            return Result(stdout="Added user rules (see 'ufw status' for running firewall):\n" + "".join(r + "\n" for r in self.ufw_rules))
        if text == "podman --version":
            return Result(stdout="podman version %s\n" % self.podman_version)
        if cmd[0] == "getenforce":
            return Result(stdout=self.selinux + "\n")
        if cmd[1:3] == ["secret", "exists"]:
            return Result(0 if cmd[3] in self.stored else 1)
        if cmd[1:3] == ["secret", "inspect"]:
            found = cmd[-1] in self.stored
            return Result(stdout=self.stored[cmd[-1]] + "\n") if found else Result(125, stderr="no such secret")
        if cmd[1:3] == ["volume", "exists"]:
            return Result(0 if cmd[3] in self.volumes else 1)
        if cmd[1:3] == ["image", "exists"]:
            return Result(0 if cmd[3] in self.images else 1)
        if cmd[:2] == ["systemctl", "is-active"]:
            return Result(0 if self.active else 3, "active\n" if self.active else "activating\n" if self.looping else "inactive\n")
        if cmd[:2] == ["systemctl", "stop"] and cmd[2] == "omb.service":
            self.active = self.looping = False
            self.busy -= self.ports
        if cmd[:2] == ["systemctl", "start"]:
            unit = "etc/systemd/system/omb.service" if self.version_8() else "etc/containers/systemd/omb.container"
            image = re.search("Image=(.*)", self.read(unit)).group(1)
            self.active, self.looping = image not in self.broken, image in self.broken
            return Result(0 if self.active else 1)
        if cmd[1:3] in (["network", "exists"], ["container", "exists"]):
            return Result(0 if cmd[3] in (self.networks if cmd[1] == "network" else self.containers) else 1)
        if cmd[1:3] == ["image", "inspect"]:
            return Result(stdout="id-of-%s\n" % cmd[-1]) if cmd[-1] in self.images else Result(1)
        if text.startswith("podman images"):
            return Result(stdout="".join("id-of-%s %s\n" % (i, re.sub(r":[^:/]+(@.*)?$", "", i)) for i in sorted(self.images)))
        if cmd[:2] == ["podman", "rmi"]:
            self.images.discard(cmd[-1][len("id-of-"):])
        if cmd[1:3] == ["secret", "rm"]:
            del self.stored[cmd[3]]
        for kind, values in (("volume", self.volumes), ("network", self.networks), ("container", self.containers)):
            if cmd[0] == "podman" and cmd[1] == kind and cmd[2] == "rm":
                values.remove(cmd[-1])
        return Result()

    def read(self, name):
        with open(os.path.join(self.folder, name)) as f:
            return f.read()

    def version_8(self):
        return 'VERSION_ID="8.' in self.read("etc/os-release")

    def pipe(self, cmd, source=None, target=None):
        """The dump of the database and its check."""
        self.calls.append(cmd)
        if target:
            with open(target, "wb") as f:
                f.write(self.dump_data)
        return Result(self.dump_code, stderr="no space left" if self.dump_code else "")

    def show(self, cmd):
        self.calls.append(cmd)
        if cmd[0] == "dnf":
            self.packages.update(cmd[3:])
        if "apt-get" in cmd and "install" in cmd:
            self.packages.update(cmd[cmd.index("install") + 1:])
        if cmd[:2] == ["podman", "pull"]:
            self.images.add(cmd[-1])
        return 0

    def stream(self, cmd, env, log, on_line):
        """Stands in for the role: it stores the secrets and starts the bridge."""
        with open(cmd[-1][1:]) as f:
            variables = json.load(f)
        passwords = json.loads(env["OMB_INSTALLER_PASSWORDS"])
        self.roles.append((cmd, env, variables, passwords))
        on_line("TASK [tokitaari.omb.omb_rhel : Start the bridge] ****")
        log.write("role output\n")
        self.branding = {}
        for item in variables["omb_branding_files"]:
            with open(item["src"], "rb") as f:
                self.branding[item["dest"]] = f.read()
        self.write_units(variables)
        if self.on_role:
            self.on_role()
        if self.role_code == 0:
            for name, value in dict(passwords["secrets"], DB_PASSWORD=passwords["database_password"]).items():
                self.stored[omb_install.secret_name(name)] = value
            if passwords["web_certificate_key"]:
                self.stored["omb-web.tls-key"] = passwords["web_certificate_key"]
            else:
                self.stored.pop("omb-web.tls-key", None)
            if variables["omb_database"] == "container":
                self.volumes.add("omb-postgres")
            self.active = True
            self.busy = self.busy - self.ports | {variables["omb_http_port"], variables["omb_management_port"]}
            self.ports = {variables["omb_http_port"], variables["omb_management_port"]}
        return self.role_code

    def write_units(self, variables):
        image = "%s:%s" % (variables["omb_image"], variables["omb_version"])
        files = {"etc/omb/application.yml": variables["omb_config"],
                 "etc/containers/systemd/omb.network": "[Network]\n",
                 "etc/containers/systemd/omb.container": "[Container]\nImage=%s\n" % image}
        if variables["omb_database"] == "container":
            files["etc/containers/systemd/omb-postgres.container"] = "Image=%s\n" % variables["omb_postgres_image"]
            files["etc/containers/systemd/omb-postgres.volume"] = "[Volume]\n"
            files["etc/systemd/system/omb-postgres-backup.timer"] = "[Timer]\n"
        if self.version_8():
            # The role writes normal services, because Podman 4.9 has no Quadlet for cgroups v1.
            files = {re.sub(r"^etc/containers/systemd/(.*)\.container$", r"etc/systemd/system/\1.service", name): text
                     for name, text in files.items() if not name.endswith((".network", ".volume"))}
        shutil.rmtree(os.path.join(self.folder, "etc/omb/branding"), ignore_errors=True)
        shutil.rmtree(os.path.join(self.folder, "etc/omb/tls"), ignore_errors=True)
        self.served = variables["omb_web_certificate"]
        if self.served:
            files["etc/omb/tls/web.crt"] = self.served
        files.update({"etc/omb/branding/" + name: content.decode() for name, content in self.branding.items()})
        for name, text in files.items():
            os.makedirs(os.path.dirname(os.path.join(self.folder, name)), exist_ok=True)
            with open(os.path.join(self.folder, name), "w") as f:
                f.write(text)
        self.networks.add("omb")
        self.containers.add("omb")

    def is_root(self):
        return self.root

    def machine(self):
        return self.arch

    def memory_mb(self):
        return self.memory

    def free_mb(self, path):
        return self.free

    def port_free(self, port):
        return port not in self.busy

    def reach(self, host, port):
        return "Connection refused" if (host, port) in self.unreachable else None

    def http_status(self, url):
        return self.http[url.rsplit("/", 1)[1]]

    def host_name(self):
        return "bridge01.example.com"

    def addresses(self):
        return self.address

    def served_certificate(self, port):
        return self.served or None


class HostTest(unittest.TestCase):
    """A temporary root folder of the bridge host and an unpacked archive."""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = os.path.join(folder.name, "root")
        self.release_folder = os.path.join(folder.name, "release")
        for name in ("etc", "var/log", "var/lib/containers"):
            os.makedirs(os.path.join(self.root, name))
        self.write_root("etc/os-release", ROCKY)
        os.makedirs(self.release_folder)
        self.write_release()
        self.system = FakeSystem(self.root)

    def write_root(self, name, text):
        path = os.path.join(self.root, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            f.write(text)

    def write_release(self, version="0.4.0", offline=None, images=None, postgres="18.7"):
        data = {"version": version, "images": images or {
            "bridge": {"name": "ghcr.io/tokitaari/omb", "tag": version, "digest": DIGEST},
            "postgres": {"name": "docker.io/library/postgres", "tag": postgres, "digest": DIGEST}}}
        if offline:
            data["offline"] = offline
        with open(os.path.join(self.release_folder, "release.json"), "w") as f:
            json.dump(data, f)

    def installer(self, terminal=None):
        self.terminal = terminal or FakeTerminal(interactive=False)
        return omb_install.Installer(omb_install.Release(self.release_folder), self.system, self.terminal, self.root)

    def install(self, values=CONTAINER, given=None, variables=None):
        given = {"ADMIN_PASSWORD": "admin-secret"} if given is None else given
        self.installer().install(Answers(values, variables), given, yes=True)
        return self.system.roles[-1]

    def state_file(self, name):
        with open(os.path.join(self.root, "var/lib/omb-installer", name)) as f:
            return f.read()


class AnswersTest(unittest.TestCase):
    """T-282: the answer file."""

    def test_the_example_file_has_all_keys_and_is_correct(self):
        with open(os.path.join(HERE, "..", "answers-example.ini")) as f:
            text = f.read()
        answers = Answers.parse(text)
        answers.complete()
        self.assertEqual("db01.example.com", omb_install.jdbc_address(answers.get("database", "url"))[0])
        for section, keys in omb_install.DEFAULTS.items():
            for key in keys:
                self.assertRegex(text, r"(?m)^(# )?%s = " % re.escape(key), section)

    def test_wrong_files_give_an_error_with_the_cause(self):
        for text, message in (
                ("[broker]\nhost = a\n", "unknown section [broker]"),
                ("[rabbitmq]\nhots = a\n", "unknown key hots in [rabbitmq]"),
                ("[rabbitmq]\npassword = a\n", "unknown key password in [rabbitmq]"),
                ("[rabbitmq]\nenabled = maybe\n", "'maybe' is not correct"),
                ("[rabbitmq]\nhost = a b\n", "'a b' is not correct"),
                ("[rabbitmq]\nuser = %s\n" % "a%n", "is not correct"),
                ("[web]\nport = 70000\n", "1 to 65535"),
                ("[database]\nurl = postgres://db/omb\n", "is not correct"),
                ("[database]\nurl = jdbc:postgresql://db/o${X}\n", "is not correct"),
                ("[secrets]\nomb-smb = a\n", "capital letters"),
                ("[secrets]\nOMB_DB_PASSWORD = a\n", "sets this variable itself"),
                ("host = a\n", "answer file"),
                ("[web]\nport = 1\nport = 2\n", "answer file")):
            with self.subTest(text), self.assertRaises(InstallError) as caught:
                Answers.parse(text)
            self.assertIn(message, str(caught.exception))

    def test_missing_answers_are_listed(self):
        with self.assertRaisesRegex(InstallError, r"\[database\] url, \[rabbitmq\] host, \[ibmmq\] connection"):
            Answers.parse("[rabbitmq]\nenabled = yes\n[ibmmq]\nenabled = yes\n").complete()
        with self.assertRaisesRegex(InstallError, "must be different"):
            Answers({"database": {"type": "container"}, "web": {"port": "8081"}}).complete()

    def test_the_saved_file_gives_the_same_answers_without_password_files(self):
        answers = Answers({"database": {"type": "container", "password-file": "db.txt"},
                           "web": {"admin-password-file": "admin.txt", "port": "9090"}}, {"OMB_SMB_NAS_PASSWORD": "nas.txt"})
        text = answers.text()
        self.assertNotIn(".txt", text)
        again = Answers.parse(text)
        self.assertEqual("9090", again.get("web", "port"))
        self.assertEqual({"OMB_SMB_NAS_PASSWORD": ""}, again.variables)
        self.assertEqual(text, again.text())

    def test_the_first_server_of_the_jdbc_url(self):
        for url, expected in (("jdbc:postgresql://db/omb", ("db", 5432)),
                              ("jdbc:postgresql://db:5433/omb?ssl=true", ("db", 5433)),
                              ("jdbc:postgresql://a:1,b:2/omb", ("a", 1)),
                              ("jdbc:postgresql://[fd00::1]:5433/omb", ("[fd00::1]", 5433))):
            self.assertEqual(expected, omb_install.jdbc_address(url))


class PasswordTest(unittest.TestCase):
    """T-283: password files, variables and the hash of the administrator."""

    def test_files_and_variables(self):
        with tempfile.TemporaryDirectory() as folder:
            with open(os.path.join(folder, "rabbit"), "w") as f:
                f.write("a {{b}} 'c' \"d\" $e\\ \n")
            answers = Answers({"database": {"type": "container"},
                               "rabbitmq": {"enabled": "yes", "host": "r", "password-file": "rabbit"}})
            found = omb_install.given_passwords(answers, folder, {"OMB_INSTALL_ADMIN_PASSWORD": "x",
                                                                  "OMB_INSTALL_IBMMQ_PASSWORD": "not used"})
            self.assertEqual({"RABBITMQ_PASSWORD": "a {{b}} 'c' \"d\" $e\\ ", "ADMIN_PASSWORD": "x"}, found)
            answers.values["rabbitmq"]["password-file"] = "missing"
            with self.assertRaisesRegex(InstallError, "cannot read the password file"):
                omb_install.given_passwords(answers, folder, {})

    def test_passwords_that_the_bridge_cannot_read_are_refused(self):
        for value in ("", "a\nb", "a${b}"):
            with self.subTest(value), self.assertRaises(InstallError):
                omb_install.check_password("x", value)

    def test_the_hash_has_the_format_of_spring_security(self):
        value = omb_install.password_hash("secret", b"0123456789abcdef")
        # InstallerPasswordHashTest checks the same value with the password encoder of the bridge.
        self.assertEqual("{pbkdf2@SpringSecurity_v5_8}30313233343536373839616263646566f88146d465f7cf7f80c0"
                         "5e36f48107fca0c6047818a7a5111b1d1efcdf0ac5d6", value)
        self.assertNotEqual(omb_install.password_hash("secret"), omb_install.password_hash("secret"))


class CheckTest(HostTest):
    """T-284: the checks of the host change nothing."""

    def test_a_correct_host(self):
        self.installer().check()
        self.assertNotIn("ERROR", self.terminal.output())
        self.assertIn("Rocky Linux 9.9", self.terminal.output())
        self.assertFalse(os.path.exists(os.path.join(self.root, "var/lib/omb-installer")))
        self.assertFalse(any(c[0] == "podman" and c[1] in ("pull", "load") for c in self.system.calls))

    def test_version_10(self):
        for system, version in (("rhel", "10.0"), ("rocky", "10.3"), ("almalinux", "10.3")):
            with self.subTest(system):
                self.setUp()
                self.write_root("etc/os-release", 'ID="%s"\nVERSION_ID="%s"\n' % (system, version))
                self.system.podman_version = "6.1.4"
                self.installer().check()
                self.assertNotIn("ERROR", self.terminal.output())

    def test_each_problem_stops_the_installation(self):
        def os_release(text):
            return lambda: self.write_root("etc/os-release", text)
        for name, change, message in (
                ("other system", os_release('ID=fedora\nNAME=Fedora\nVERSION_ID=41\n'), "version 8, 9 or 10"),
                ("major 7", os_release('ID="rhel"\nVERSION_ID="7.9"\n'), "needs RHEL, Rocky Linux or AlmaLinux, version 8, 9 or 10"),
                ("8.9", os_release('ID="rocky"\nVERSION_ID="8.9"\n'), "8.10 is necessary"),
                ("major 11", os_release('ID="rhel"\nVERSION_ID="11.0"\n'), "version 8, 9 or 10"),
                ("9.4", os_release('ID="almalinux"\nVERSION_ID="9.4"\n'), "9.5 or later"),
                ("processor", lambda: setattr(self.system, "arch", "s390x"), "processor type s390x"),
                ("podman", lambda: setattr(self.system, "podman_version", "4.9.4"), "version 5 or later"),
                ("disk", lambda: setattr(self.system, "free", 500), "3 GB is necessary"),
                ("port", lambda: self.system.busy.add(8080), "port 8080 is not free")):
            with self.subTest(name):
                self.setUp()
                change()
                for command in (lambda: self.installer().check(), self.install):
                    with self.assertRaisesRegex(InstallError, "Nothing changed"):
                        command()
                    self.assertIn(message, self.terminal.output())
                self.assertEqual([], self.system.roles)

    def test_missing_packages(self):
        self.system.packages.clear()
        self.installer().check()
        self.assertIn("package podman is available", self.terminal.output())
        self.system.available = False
        with self.assertRaises(InstallError):
            self.installer().check()

    def test_warnings_do_not_stop(self):
        self.system.selinux, self.system.memory = "Permissive", 1000
        self.system.unreachable.add(("mq02", 1415))
        self.installer().check(Answers({"database": {"type": "container"}, "ibmmq": {
            "enabled": "yes", "connection": "mq01(1414),mq02(1415)", "queue-manager": "QM1", "channel": "C", "user": "u"}}))
        self.assertIn("OK    IBM MQ: connection to mq01:1414", self.terminal.output())
        self.assertIn("WARN  IBM MQ: no connection to mq02:1415", self.terminal.output())
        self.assertIn("SELinux is permissive", self.terminal.output())

    def test_an_external_database_without_connection_is_an_error(self):
        self.system.unreachable.add(("db", 5432))
        with self.assertRaises(InstallError):
            self.installer().check(Answers({"database": {"url": "jdbc:postgresql://db/omb"}}))

    def test_an_installation_of_the_ansible_role_is_not_changed(self):
        self.write_root("etc/omb/application.yml", "omb: {}\n")
        for command in (lambda: self.installer().check(), self.install):
            with self.assertRaisesRegex(InstallError, "without this installer"):
                command()

    def test_not_root(self):
        self.system.root = False
        with self.assertRaisesRegex(InstallError, "with sudo"):
            self.installer().check()


class PipeTest(HostTest):
    """T-299: only root can read the dump."""

    def test_the_file_and_the_error(self):
        system, path = omb_install.System(), os.path.join(self.root, "dump")
        self.assertEqual(0, system.pipe(["printf", "a\\0b"], target=path).returncode)
        self.assertEqual(0o600, stat.S_IMODE(os.stat(path).st_mode))
        self.assertEqual(0, system.pipe(["grep", "-qa", "b"], source=path).returncode)
        result = system.pipe(["sh", "-c", "echo full >&2; exit 3"], target=path)
        self.assertEqual((3, "full\n"), (result.returncode, result.stderr))


class PortTest(unittest.TestCase):
    """T-284: a port is free when no program listens on it. The check opens no port itself."""

    def test_a_listening_port_is_not_free(self):
        system = omb_install.System()
        addresses = [(socket.AF_INET, "127.0.0.1")]
        if os.path.exists("/proc/net/tcp6"):
            addresses.append((socket.AF_INET6, "::1"))
        for family, address in addresses:
            with self.subTest(address), socket.socket(family) as s:
                s.bind((address, 0))
                port = s.getsockname()[1]
                self.assertTrue(system.port_free(port))
                s.listen()
                self.assertFalse(system.port_free(port))


class InstallTest(HostTest):
    """T-285: a new installation gives the role the correct variables and passwords."""

    def test_the_role_gets_the_answers(self):
        cmd, env, variables, passwords = self.install(
            {"database": {"type": "container"},
             "rabbitmq": {"enabled": "yes", "host": "rabbit.example.com", "virtual-host": "prod"},
             "web": {"port": "9090", "admin-user": "ops"}},
            {"ADMIN_PASSWORD": "admin-secret", "RABBITMQ_PASSWORD": "rabbit-secret", "OMB_SMB_NAS_PASSWORD": "nas-secret"},
            {"OMB_SMB_NAS_PASSWORD": ""})
        self.assertEqual("ghcr.io/tokitaari/omb:0.4.0@" + DIGEST, variables["omb_image"] + ":" + variables["omb_version"])
        self.assertEqual("docker.io/library/postgres:18.7@" + DIGEST, variables["omb_postgres_image"])
        self.assertEqual({"RABBITMQ_HOST": "rabbit.example.com", "RABBITMQ_PORT": "5672", "RABBITMQ_USER": "omb",
                          "SPRING_RABBITMQ_VIRTUALHOST": "prod", "OMB_IBMMQ_ENABLED": "false"}, variables["omb_environment"])
        self.assertEqual((9090, False, False), (variables["omb_http_port"], variables["omb_auto_update"],
                                                variables["omb_install_packages"]))
        self.assertIn('username: "ops"', variables["omb_config"])
        self.assertIn("source: database", variables["omb_config"])
        self.assertEqual({"RABBITMQ_PASSWORD", "OMB_SMB_NAS_PASSWORD", "OMB_ADMIN_PASSWORD_HASH"}, set(passwords["secrets"]))
        self.assertGreaterEqual(len(passwords["database_password"]), 40)
        everything = json.dumps([cmd, variables]) + self.terminal.output() + self.state_file("answers.ini") + self.state_file("state.json")
        for secret in ("admin-secret", "rabbit-secret", "nas-secret", passwords["database_password"]):
            self.assertNotIn(secret, everything)
        self.assertIn("http://bridge01.example.com:9090 (user ops)", self.terminal.output())

    def test_the_files_of_the_installer_are_only_for_root(self):
        self.install()
        for name in ("var/lib/omb-installer/answers.ini", "var/lib/omb-installer/state.json", "var/log/omb-installer.log"):
            self.assertEqual(0o600, stat.S_IMODE(os.stat(os.path.join(self.root, name)).st_mode), name)
        self.assertEqual({"version": "0.4.0", "completed": "0.4.0", "status": "installed", "database": "container",
                          "postgres": "18.7"},
                         {k: v for k, v in json.loads(self.state_file("state.json")).items() if k != "changed"})

    def test_missing_packages_and_images_come_first(self):
        self.system.packages.clear()
        self.install()
        commands = [" ".join(c) for c in self.system.calls]
        dnf = commands.index("dnf -y install podman container-selinux ansible-core")
        pull = commands.index("podman pull -q ghcr.io/tokitaari/omb:0.4.0@" + DIGEST)
        self.assertLess(dnf, pull)
        self.assertIn("podman pull -q docker.io/library/postgres:18.7@" + DIGEST, commands)

    def test_an_external_database_needs_no_postgresql_image(self):
        _, _, variables, passwords = self.install({"database": {"url": "jdbc:postgresql://db/omb", "user": "bridge"}},
                                                  {"ADMIN_PASSWORD": "a", "DB_PASSWORD": "db-secret"})
        self.assertEqual(("external", "jdbc:postgresql://db/omb", "bridge"), (
            variables["omb_database"], variables["omb_database_url"], variables["omb_database_user"]))
        self.assertEqual("db-secret", passwords["database_password"])
        self.assertFalse([c for c in self.system.calls if c[:2] == ["podman", "pull"] and "postgres" in c[-1]])

    def test_a_registry_mirror_gives_the_same_digest(self):
        _, _, variables, _ = self.install({"database": {"type": "container"}, "images": {
            "bridge": "registry.example.com:5000/omb", "postgres": "registry.example.com:5000/postgres"}})
        self.assertEqual("registry.example.com:5000/omb", variables["omb_image"])
        self.assertEqual("0.4.0@" + DIGEST, variables["omb_version"])
        self.assertEqual("registry.example.com:5000/postgres:18.7@" + DIGEST, variables["omb_postgres_image"])

    def test_missing_passwords_stop_before_the_first_change(self):
        with self.assertRaisesRegex(InstallError, "missing passwords: RABBITMQ_PASSWORD, ADMIN_PASSWORD.*OMB_INSTALL_ADMIN_PASSWORD"):
            self.install({"database": {"type": "container"}, "rabbitmq": {"enabled": "yes", "host": "r"}}, {})
        self.assertEqual([], self.system.roles)
        self.assertFalse(os.path.exists(os.path.join(self.root, "var/lib/omb-installer")))

    def test_without_yes_nothing_changes(self):
        with self.assertRaisesRegex(InstallError, "add --yes"):
            self.installer().install(Answers(CONTAINER), {"ADMIN_PASSWORD": "a"})
        self.assertEqual([], self.system.roles)

    def test_a_connection_that_is_not_ready_gives_a_warning(self):
        self.system.http["readiness"] = 503
        self.install()
        self.assertIn("a connection is not ready", self.terminal.output())

    def test_a_volume_without_its_password_is_not_used(self):
        self.system.volumes.add("omb-postgres")
        with self.assertRaisesRegex(InstallError, "volume omb-postgres exists"):
            self.install()


class FailureTest(HostTest):
    """T-299: a failure shows the cause, not only the end of a Java stack trace."""

    def test_the_cause_is_visible(self):
        journal = "Caused by: ERROR: syntax error at THIS\n" + "\tat org.postgresql.X(X.java:1)\n\n" * 100
        journal += "\t... 107 common frames omitted\nomb.service: Failed with result 'exit-code'.\n"
        run = self.system.run
        self.system.run = lambda cmd, **k: Result(stdout=journal) if cmd[0] == "journalctl" else run(cmd, **k)
        self.system.role_code = 2
        with self.assertRaises(InstallError):
            self.install()
        self.assertIn("  | Caused by: ERROR: syntax error at THIS\n  | omb.service: Failed", self.terminal.output())


class UbuntuTest(HostTest):
    """T-317: Ubuntu has other packages, AppArmor in the place of SELinux, and ufw in the place of firewalld."""

    RULES = ["ufw allow 22/tcp",
             "ufw allow from 10.89.0.0/24 to any port 53 comment 'Open Message Bridge'",
             "ufw route allow from 10.89.0.0/24 comment 'Open Message Bridge'",
             "ufw route allow to 10.89.0.0/24 port 8080 proto tcp comment 'Open Message Bridge'",
             "ufw route allow to 10.89.0.0/24 port 8081 proto tcp comment 'Open Message Bridge'"]

    def setUp(self):
        super().setUp()
        self.write_root("etc/os-release", UBUNTU)
        self.write_root("sys/module/apparmor/parameters/enabled", "Y\n")
        self.system.packages = {"podman", "aardvark-dns", "ansible-core"}
        self.system.podman_version = "5.7.0"

    def deletions(self):
        return [" ".join(c) for c in self.system.calls if c[0] == "ufw" and "delete" in c]

    def test_a_correct_host(self):
        self.installer().check()
        output = self.terminal.output()
        self.assertIn("OK    Ubuntu 26.04, x86_64", output)
        self.assertIn("OK    AppArmor is on", output)
        self.assertNotIn("SELinux", output)
        self.assertNotIn("WARN", output)

    def test_other_versions(self):
        for version in ("24.04", "25.10", "28.04"):
            with self.subTest(version):
                self.write_root("etc/os-release", UBUNTU.replace("26.04", version))
                with self.assertRaisesRegex(InstallError, "Nothing changed"):
                    self.installer().check()
                self.assertIn("Ubuntu %s: the installer needs" % version, self.terminal.output())

    def test_missing_packages(self):
        self.system.packages.clear()
        self.install()
        commands = [" ".join(c) for c in self.system.calls]
        self.assertIn("  - install with apt: podman, aardvark-dns, ansible-core", self.terminal.output())
        update = next(i for i, c in enumerate(commands) if c.endswith("apt-get update"))
        install = next(i for i, c in enumerate(commands) if c.endswith("install podman aardvark-dns ansible-core"))
        self.assertLess(update, install)
        self.assertIn("DEBIAN_FRONTEND=noninteractive", commands[install])
        self.assertFalse([c for c in commands if c.startswith(("dnf", "rpm"))])

    def test_no_package_source(self):
        self.system.packages.clear()
        self.system.available = False
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.installer().check()
        self.assertIn("apt does not find it. Run apt-get update", self.terminal.output())

    def test_without_apparmor(self):
        os.remove(os.path.join(self.root, "sys/module/apparmor/parameters/enabled"))
        self.installer().check()
        self.assertIn("WARN  AppArmor is off", self.terminal.output())

    def test_the_plan_shows_the_rules_of_an_active_firewall(self):
        self.system.ufw = True
        self.install()
        self.assertIn("  - ufw: let the containers of the bridge connect to other systems", self.terminal.output())
        self.assertIn("  - open port 8080 in ufw", self.terminal.output())
        for ufw in (None, False):
            self.setUp()
            self.system.ufw = ufw
            self.install()
            self.assertNotIn("ufw", self.terminal.output())

    def test_a_management_port_that_is_local_again_is_closed(self):
        self.system.ufw, self.system.ufw_rules = True, self.RULES
        self.install({"database": {"type": "container"}, "web": {"management-address": "0.0.0.0"}})
        self.assertEqual([], self.deletions())
        self.install({"database": {"type": "container"}}, {})
        self.assertEqual(["ufw --force route delete allow to 10.89.0.0/24 port 8081 proto tcp"], self.deletions())

    def test_a_new_web_port_keeps_the_rule_of_the_container_port(self):
        self.system.ufw, self.system.ufw_rules = True, self.RULES
        self.install()
        self.install({"database": {"type": "container"}, "web": {"port": "9090"}}, {})
        self.assertEqual([], self.deletions())

    def test_uninstall_removes_only_the_rules_of_the_bridge(self):
        self.system.ufw, self.system.ufw_rules = True, self.RULES
        self.install()
        self.installer().uninstall(yes=True)
        self.assertEqual(["ufw --force delete allow from 10.89.0.0/24 to any port 53",
                          "ufw --force route delete allow from 10.89.0.0/24",
                          "ufw --force route delete allow to 10.89.0.0/24 port 8080 proto tcp",
                          "ufw --force route delete allow to 10.89.0.0/24 port 8081 proto tcp"], self.deletions())


class Version8Test(HostTest):
    """T-333: version 8 has Podman 4.9 and normal systemd services in the place of Quadlet."""

    def setUp(self):
        super().setUp()
        self.write_root("etc/os-release", ROCKY.replace("9.9", "8.10"))
        self.system.packages.add("podman-plugins")
        self.system.podman_version = "4.9.4-rhel"

    def exists(self, name):
        return os.path.exists(os.path.join(self.root, name))

    def test_a_correct_host(self):
        for system in ("rhel", "rocky", "almalinux"):
            with self.subTest(system):
                self.write_root("etc/os-release", 'ID="%s"\nVERSION_ID="8.10"\n' % system)
                self.installer().check()
                self.assertNotIn("ERROR", self.terminal.output())
                self.assertIn("OK    Podman 4.9.4", self.terminal.output())

    def test_an_older_podman_is_refused(self):
        # A different stream of the module container-tools has an older Podman.
        self.system.podman_version = "4.0.2"
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.installer().check()
        self.assertIn("Podman 4.0.2: version 4.9 or later is necessary", self.terminal.output())

    def test_the_names_of_the_containers_need_a_package(self):
        self.system.packages.clear()
        self.install()
        self.assertIn(["dnf", "-y", "install", "podman", "podman-plugins", "container-selinux", "ansible-core"], self.system.calls)

    def test_ansible_uses_the_python_with_the_modules_of_the_system(self):
        self.assertEqual("/usr/libexec/platform-python", self.install()[2]["ansible_python_interpreter"])
        self.setUp()
        self.write_root("etc/os-release", ROCKY)
        self.system.podman_version = "5.8.2"
        self.assertNotIn("ansible_python_interpreter", self.install()[2])

    def test_a_failed_update_goes_back(self):
        self.install()
        before = self.system.read("etc/systemd/system/omb.service")
        self.write_release("0.5.0")
        self.system.role_code = 2
        with self.assertRaisesRegex(InstallError, "0.5.0 failed.*0.4.0 runs again"):
            self.installer().update(yes=True)
        self.assertEqual(before, self.system.read("etc/systemd/system/omb.service"))

    def test_an_update_needs_the_old_image(self):
        self.install()
        self.write_release("0.5.0")
        self.system.images.clear()
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.installer().update(yes=True)

    def test_uninstall_removes_the_services(self):
        self.install()
        self.write_root("etc/systemd/system/omb-other.service", "x")
        self.installer().uninstall(yes=True)
        for service in ("omb.service", "omb-postgres.service"):
            self.assertFalse(self.exists("etc/systemd/system/" + service))
            self.assertIn(["systemctl", "disable", service], self.system.calls)
        self.assertTrue(self.exists("etc/systemd/system/omb-other.service"))
        self.assertEqual(set(), self.system.images)

    def test_a_service_of_the_ansible_role_is_not_changed(self):
        self.write_root("etc/systemd/system/omb.service", "x")
        with self.assertRaisesRegex(InstallError, "without this installer"):
            self.installer().check()


class StartTest(unittest.TestCase):
    """T-334: the start file finds Python, and the code has only the syntax of Python 3.6 (version 8)."""

    SOURCE = os.path.join(HERE, "..")

    def test_the_syntax_of_python_3_6(self):
        for name in ("omb_install.py", "omb_install_kubernetes.py"):
            with open(os.path.join(self.SOURCE, name), encoding="utf-8") as f:
                text = f.read()
            ast.parse(text, feature_version=(3, 6))
            # Python 3.6 does not have these arguments.
            self.assertFalse(re.findall(r"\btext=True|capture_output=|add_subparsers\(.*required", text), name)

    def start(self, path, programs):
        return subprocess.run([shutil.which("sh"), path, "--help"], env={"PATH": programs}, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, universal_newlines=True)

    def test_the_start_file(self):
        with tempfile.TemporaryDirectory() as folder:
            for name in ("dirname", "readlink"):
                os.symlink(shutil.which(name), os.path.join(folder, name))
            os.symlink(sys.executable, os.path.join(folder, "python3"))
            link = os.path.join(folder, "omb-install")
            os.symlink(os.path.abspath(os.path.join(self.SOURCE, "omb-install")), link)
            result = self.start(link, folder)
            self.assertEqual((0, ""), (result.returncode, result.stderr))
            self.assertIn("usage: omb-install", result.stdout)

    def test_an_error_of_the_kubernetes_part_has_no_stack_trace(self):
        with tempfile.TemporaryDirectory() as folder:
            for name in ("omb-install", "omb_install.py", "omb_install_kubernetes.py"):
                shutil.copy(os.path.join(self.SOURCE, name), folder)
            with open(os.path.join(folder, "release.json"), "w") as f:
                json.dump({"version": "0.4.0", "images": {}}, f)
            os.makedirs(os.path.join(folder, "chart"))
            programs = os.path.join(folder, "bin")
            os.makedirs(programs)
            os.symlink(sys.executable, os.path.join(programs, "python3"))
            for name in ("dirname", "readlink"):
                os.symlink(shutil.which(name), os.path.join(programs, name))
            result = subprocess.run([shutil.which("sh"), os.path.join(folder, "omb-install"), "check", "--kubernetes"],
                                    env={"PATH": programs}, stdout=subprocess.PIPE, stderr=subprocess.PIPE, universal_newlines=True)
            self.assertEqual(1, result.returncode)
            self.assertTrue(result.stderr.startswith("ERROR: "), result.stderr)
            self.assertFalse(os.path.exists(os.path.join(folder, "__pycache__")))

    @unittest.skipIf(os.path.exists("/usr/libexec/platform-python"), "this host always has Python")
    def test_without_python(self):
        with tempfile.TemporaryDirectory() as folder:
            for name in ("dirname", "readlink"):
                os.symlink(shutil.which(name), os.path.join(folder, name))
            result = self.start(os.path.join(self.SOURCE, "omb-install"), folder)
            self.assertEqual((1, "ERROR: Python 3 is necessary\n"), (result.returncode, result.stderr))


class SecondRunTest(HostTest):
    """T-286: a second run keeps the passwords and the database."""

    def test_the_current_passwords_stay(self):
        _, _, _, first = self.install({"database": {"type": "container"}, "rabbitmq": {"enabled": "yes", "host": "r"}},
                                      {"ADMIN_PASSWORD": "a", "RABBITMQ_PASSWORD": "r {{1}}"})
        _, _, variables, second = self.install({"database": {"type": "container"}, "rabbitmq": {"enabled": "yes", "host": "r2"}}, {})
        self.assertEqual(first, second)
        self.assertEqual("r2", variables["omb_environment"]["RABBITMQ_HOST"])

    def test_the_same_administrator_password_keeps_its_hash(self):
        # An answer file gives the password in each run. A new salt restarts the bridge without a cause.
        answers = {"database": {"type": "container"}}
        first, same, other = [self.install(answers, {"ADMIN_PASSWORD": p})[3] for p in ("a", "a", "b")]
        self.assertEqual(first, same)
        self.assertNotEqual(first, other)

    def test_a_new_port_closes_the_old_port_in_the_firewall(self):
        self.install()
        self.install({"database": {"type": "container"}, "web": {"port": "9090"}}, {})
        commands = [" ".join(c) for c in self.system.calls if c[0] == "firewall-cmd"]
        self.assertEqual(["firewall-cmd --state", "firewall-cmd --remove-port=8080/tcp",
                          "firewall-cmd --permanent --remove-port=8080/tcp"], commands)
        self.install({"database": {"type": "container"}, "web": {"port": "9090"}}, {})
        self.assertEqual(3, len([c for c in self.system.calls if c[0] == "firewall-cmd"]))

    def test_a_management_port_on_the_network_is_also_closed(self):
        self.install({"database": {"type": "container"}, "web": {"management-address": "0.0.0.0"}})
        self.install({"database": {"type": "container"}}, {})
        self.assertIn(["firewall-cmd", "--permanent", "--remove-port=8081/tcp"], self.system.calls)
        self.assertNotIn(["firewall-cmd", "--permanent", "--remove-port=8080/tcp"], self.system.calls)

    def test_the_password_of_a_removed_connection_goes_away(self):
        self.install(variables={"OMB_SMB_NAS_PASSWORD": ""}, given={"ADMIN_PASSWORD": "a", "OMB_SMB_NAS_PASSWORD": "n"})
        self.install(given={})
        self.assertEqual({"omb-db-password", "omb-omb-admin-password-hash"}, set(self.system.stored))

    def test_the_type_of_the_database_does_not_change(self):
        self.install()
        with self.assertRaisesRegex(InstallError, "does not change the type"):
            self.install({"database": {"url": "jdbc:postgresql://db/omb"}}, {"DB_PASSWORD": "x"})

    def test_a_failed_run_can_be_repeated_with_the_same_database_password(self):
        self.system.role_code = 2
        with self.assertRaisesRegex(InstallError, "the installation failed"):
            self.install()
        self.assertIn("role output", self.terminal.output())
        self.assertEqual("installing", json.loads(self.state_file("state.json"))["status"])
        # The role stored the secret and made the volume before it failed.
        password = self.system.roles[-1][3]["database_password"]
        self.system.stored["omb-db-password"] = password
        self.system.volumes.add("omb-postgres")
        self.system.role_code = 0
        self.assertEqual(password, self.install()[3]["database_password"])
        self.assertEqual("installed", json.loads(self.state_file("state.json"))["status"])

    def test_a_different_version_is_not_changed(self):
        self.install()
        self.write_release("0.5.0")
        with self.assertRaisesRegex(InstallError, "version 0.4.0 is installed.*omb-install update"):
            self.install()
        # Also after a run of 0.4.0 that failed later: the installed version is not lost.
        self.write_release("0.4.0")
        self.system.role_code = 2
        with self.assertRaises(InstallError):
            self.install()
        self.write_release("0.5.0")
        self.system.role_code = 0
        with self.assertRaisesRegex(InstallError, "omb-install update"):
            self.install()

    def test_a_corrected_installer_repeats_a_first_installation_that_failed(self):
        self.system.role_code = 2
        with self.assertRaises(InstallError):
            self.install()
        self.write_release("0.4.1")
        self.system.role_code = 0
        self.install()
        self.assertEqual("0.4.1", json.loads(self.state_file("state.json"))["completed"])


class QuestionsTest(HostTest):
    """T-287: the questions."""

    def test_a_first_installation(self):
        # Database, RabbitMQ yes with a wrong and a correct host, port, virtual host, user, no IBM MQ, variables.
        # Then HTTPS, port, certificate, more names, administrator, more users, branding, continue.
        lines = ["2", "y", "a b", "rabbit", "", "", "", "n", "omb-x", "OMB_SMB_NAS_PASSWORD", "", "", "", "", "ops", "", "", "y"]
        passwords = ["r", "r", "one", "two", "one", "one", "nas", "nas"]
        terminal = FakeTerminal(lines, passwords)
        self.installer(terminal).install()
        self.assertEqual(([], []), (terminal.lines, terminal.passwords))
        _, _, variables, stored = self.system.roles[0]
        self.assertEqual("rabbit", variables["omb_environment"]["RABBITMQ_HOST"])
        self.assertEqual("nas", stored["secrets"]["OMB_SMB_NAS_PASSWORD"])
        for text in ("'a b' is not correct", "capital letters", "the two inputs are different", "store 4 password(s)"):
            self.assertIn(text, terminal.output())

    def test_the_second_run_shows_the_current_answers(self):
        self.install({"database": {"type": "container"}, "rabbitmq": {"enabled": "yes", "host": "rabbit"}},
                     {"ADMIN_PASSWORD": "a", "RABBITMQ_PASSWORD": "r"})
        terminal = FakeTerminal([""] * 12 + ["y"], ["", ""])
        self.installer(terminal).install()
        self.assertEqual([], terminal.lines)
        self.assertIn("Host [rabbit]", terminal.output())
        self.assertIn("[keep the current one]", terminal.output())
        self.assertIn("  - keep the current passwords", terminal.output())
        self.assertEqual(self.system.roles[0][3], self.system.roles[1][3])
        self.assertEqual(self.system.roles[0][2], self.system.roles[1][2])

    def test_no_to_the_last_question_changes_nothing(self):
        terminal = FakeTerminal(["2", "n", "n", "", "", "", "", "", "", "", "", ""], ["a", "a"])
        self.installer(terminal).install()
        self.assertIn("Nothing changed.", terminal.output())
        self.assertEqual([], self.system.roles)
        self.assertFalse(os.path.exists(os.path.join(self.root, "var/lib/omb-installer")))


USERS = """[database]
type = container
[web]
admin-user = ops
[user anna]
role = operator
password-file = anna.txt
[user Eva.Smith]
role = viewer
"""
USER_PASSWORDS = {"ADMIN_PASSWORD": "a", "WEB_USER_ANNA_PASSWORD": "anna-secret", "WEB_USER_EVA_2E_SMITH_PASSWORD": "eva-secret"}


class UsersTest(HostTest):
    """T-336 and T-337: more users of the web UI."""

    def run_with(self, text, given):
        self.installer().install(Answers.parse(text), given, yes=True)
        return self.system.roles[-1]

    def test_the_sections_give_names_roles_and_passwords(self):
        answers = Answers.parse(USERS)
        answers.complete()
        self.assertEqual({"anna": {"role": "operator", "password-file": "anna.txt"},
                          "Eva.Smith": {"role": "viewer", "password-file": ""}}, answers.users)
        self.assertEqual({"ADMIN_PASSWORD", "WEB_USER_ANNA_PASSWORD", "WEB_USER_EVA_2E_SMITH_PASSWORD"},
                         set(omb_install.password_names(answers)))
        text = answers.text()
        self.assertNotIn("anna.txt", text)
        self.assertEqual(text, Answers.parse(text).text())
        self.assertNotIn("[user", Answers(CONTAINER).text())

    def test_password_files_and_variables(self):
        with tempfile.TemporaryDirectory() as folder:
            with open(os.path.join(folder, "anna.txt"), "w") as f:
                f.write("anna-secret\n")
            found = omb_install.given_passwords(Answers.parse(USERS), folder,
                                                {"OMB_INSTALL_WEB_USER_EVA_2E_SMITH_PASSWORD": "eva-secret"})
        self.assertEqual({"WEB_USER_ANNA_PASSWORD": "anna-secret", "WEB_USER_EVA_2E_SMITH_PASSWORD": "eva-secret"}, found)

    def test_wrong_sections(self):
        for text, message in (
                ("[user anna]\n", "[user anna] role: use viewer or operator or admin"),
                ("[user anna]\nrole = root\n", "[user anna] role: use viewer"),
                ("[user anna]\nrole = viewer\npassword = x\n", "unknown key password in [user anna]"),
                ("[user]\nrole = viewer\n", "a user name has"),
                ("[user a b]\nrole = viewer\n", "a user name has"),
                ('[user a"b]\nrole = viewer\n', "a user name has"),
                ("[user ${X}]\nrole = viewer\n", "a user name has"),
                ("[user %s]\nrole = viewer\n" % ("a" * 65), "a user name has"),
                ("[users]\n", "unknown section [users]"),
                ("[user anna]\nrole = viewer\n[user anna]\nrole = viewer\n", "answer file"),
                ("[user anna]\nrole = viewer\n[user Anna]\nrole = viewer\n", "two web UI users have the name anna"),
                ("[user anna]\nrole = viewer\n[user anna ]\nrole = admin\n", "two sections [user anna]"),
                ("[user %s]\nrole = viewer\n" % ("a" + "." * 57), "too many of the characters . _ @ -"),
                ("[user Admin]\nrole = viewer\n", "two web UI users have the name admin"),
                ("[user anna]\nrole = viewer\n[secrets]\nWEB_USER_ANNA_PASSWORD =\n", "sets the variable WEB_USER_ANNA_PASSWORD itself"),
                ("[user anna]\nrole = viewer\n[secrets]\nOMB_WEB_USER_ANNA_PASSWORD_HASH =\n", "sets the variable OMB_WEB_USER_ANNA_PASSWORD_HASH itself")):
            with self.subTest(text), self.assertRaises(InstallError) as caught:
                Answers.parse("[database]\ntype = container\n" + text).complete()
            self.assertIn(message, str(caught.exception))

    def test_the_longest_names_fit_into_a_kubernetes_secret(self):
        for name in ("a" * 64, "a" + "." * 55):
            answers = Answers.parse("[user %s]\nrole = viewer\n" % name)
            self.assertLessEqual(len(omb_install.hash_variable(omb_install.user_password(name))), 253)
            self.assertEqual([name], list(answers.users))

    def test_a_variable_of_an_earlier_version_with_such_a_name_stays(self):
        # Version 0.6 permitted these names for the passwords of connections.
        text = USERS + "[secrets]\nWEB_USER_MQ_PASSWORD =\nOMB_WEB_USER_MQ_PASSWORD_HASH =\n"
        given = dict(USER_PASSWORDS, WEB_USER_MQ_PASSWORD="mq", OMB_WEB_USER_MQ_PASSWORD_HASH="x")
        secrets = self.run_with(text, given)[3]["secrets"]
        self.assertEqual(("mq", "x"), (secrets["WEB_USER_MQ_PASSWORD"], secrets["OMB_WEB_USER_MQ_PASSWORD_HASH"]))
        self.assertTrue(secrets["OMB_WEB_USER_ANNA_PASSWORD_HASH"].startswith("{pbkdf2"))
        self.assertEqual(secrets, self.run_with(text, {})[3]["secrets"])
        self.write_release("0.4.1")
        self.installer().update(yes=True)
        self.assertEqual(secrets, self.system.roles[-1][3]["secrets"])

    def test_the_password_of_a_removed_connection_is_not_the_hash_of_a_user(self):
        variable = "OMB_WEB_USER_ANNA_PASSWORD_HASH"
        self.run_with("[database]\ntype = container\n[secrets]\n%s =\n" % variable, {"ADMIN_PASSWORD": "a", variable: "{x}plain"})
        with self.assertRaisesRegex(InstallError, "missing passwords: WEB_USER_ANNA_PASSWORD"):
            self.run_with("[database]\ntype = container\n[user anna]\nrole = viewer\n", {})

    def test_two_names_never_have_the_same_variable(self):
        names = ["a.b", "a-b", "a_b", "a@b", "ab", "a_2e_b", "a2eb", "a__b", "a._b", "a_.b", "_ab", "ab_"]
        self.assertEqual(len(names), len({omb_install.user_password(name) for name in names}))
        for name in names:
            variable = omb_install.hash_variable(omb_install.user_password(name))
            self.assertRegex(variable, "^OMB_WEB_USER_[A-Z0-9_]+_PASSWORD_HASH$")

    def test_the_role_gets_the_users_and_only_hashes(self):
        cmd, _, variables, passwords = self.run_with(USERS, USER_PASSWORDS)
        self.assertIn("""    users:
      - username: "ops"
        password: "${OMB_ADMIN_PASSWORD_HASH}"
        roles: [admin]
      - username: "anna"
        password: "${OMB_WEB_USER_ANNA_PASSWORD_HASH}"
        roles: [operator]
      - username: "Eva.Smith"
        password: "${OMB_WEB_USER_EVA_2E_SMITH_PASSWORD_HASH}"
        roles: [viewer]
  routes: []
""", variables["omb_config"])
        stored = passwords["secrets"]["OMB_WEB_USER_ANNA_PASSWORD_HASH"]
        self.assertEqual(stored, omb_install.password_hash("anna-secret", bytes.fromhex(stored.split("}")[1])[:16]))
        self.assertNotIn("WEB_USER_ANNA_PASSWORD", passwords["secrets"])
        everything = json.dumps([cmd, variables, passwords]) + self.terminal.output() + self.state_file("answers.ini")
        self.assertNotIn("anna-secret", everything)
        self.assertIn("more users of the web UI: anna (operator), Eva.Smith (viewer)", self.terminal.output())

    def test_a_new_user_needs_a_password(self):
        with self.assertRaisesRegex(InstallError, "missing passwords: WEB_USER_ANNA_PASSWORD.*OMB_INSTALL_WEB_USER_ANNA_PASSWORD"):
            self.run_with(USERS, {"ADMIN_PASSWORD": "a", "WEB_USER_EVA_2E_SMITH_PASSWORD": "e"})
        self.assertEqual([], self.system.roles)

    def test_the_next_run_keeps_the_passwords(self):
        first = self.run_with(USERS, USER_PASSWORDS)[3]
        self.assertEqual(first, self.run_with(USERS, {})[3])
        self.assertEqual(first, self.run_with(USERS, USER_PASSWORDS)[3])
        changed = self.run_with(USERS, {"WEB_USER_ANNA_PASSWORD": "new"})[3]["secrets"]
        self.assertEqual({"OMB_WEB_USER_ANNA_PASSWORD_HASH"},
                         {name for name, value in changed.items() if first["secrets"][name] != value})

    def test_an_update_keeps_the_users(self):
        _, _, before, first = self.run_with(USERS, USER_PASSWORDS)
        self.write_release("0.4.1")
        self.installer().update(yes=True)
        _, _, after, second = self.system.roles[-1]
        self.assertEqual((before["omb_config"], first), (after["omb_config"], second))

    def test_a_user_without_section_is_removed(self):
        self.run_with(USERS, USER_PASSWORDS)
        _, _, variables, _ = self.run_with(USERS.split("[user Eva")[0], {})
        self.assertNotIn("Eva", variables["omb_config"])
        self.assertIn("REMOVE these users of the web UI, because the answers do not have them: Eva.Smith", self.terminal.output())
        self.assertIn("omb-omb-web-user-anna-password-hash", self.system.stored)
        self.assertNotIn("omb-omb-web-user-eva-2e-smith-password-hash", self.system.stored)

    def remove_eva_in_a_run_that_fails(self):
        self.run_with(USERS, USER_PASSWORDS)
        self.system.role_code = 2
        with self.assertRaises(InstallError):
            self.run_with(USERS.split("[user Eva")[0], {})
        self.system.role_code = 0
        self.assertIn("omb-omb-web-user-eva-2e-smith-password-hash", self.system.stored)

    def test_the_run_after_a_failure_removes_the_password(self):
        self.remove_eva_in_a_run_that_fails()
        self.run_with(USERS.split("[user Eva")[0], {})
        self.assertNotIn("omb-omb-web-user-eva-2e-smith-password-hash", self.system.stored)
        self.assertNotIn("obsolete", json.loads(self.state_file("state.json")))
        with self.assertRaisesRegex(InstallError, "missing passwords: WEB_USER_EVA"):
            self.run_with(USERS, {})

    def test_the_run_after_a_failure_restarts_the_bridge(self):
        """The role can write a new role of a user and then stop before the restart. The next run sees no change."""
        self.assertFalse(self.run_with(USERS, USER_PASSWORDS)[2]["omb_restart"])
        self.assertFalse(self.run_with(USERS, {})[2]["omb_restart"])
        self.system.role_code = 2
        for _ in range(2):
            with self.assertRaises(InstallError):
                self.run_with(USERS.replace("operator", "viewer"), {})
        self.system.role_code = 0
        self.assertTrue(self.run_with(USERS.replace("operator", "viewer"), {})[2]["omb_restart"])
        self.assertFalse(self.run_with(USERS.replace("operator", "viewer"), {})[2]["omb_restart"])

    def test_a_removed_user_can_come_back_after_a_failure(self):
        self.remove_eva_in_a_run_that_fails()
        self.run_with(USERS, {})
        self.assertIn("omb-omb-web-user-eva-2e-smith-password-hash", self.system.stored)
        self.assertNotIn("obsolete", json.loads(self.state_file("state.json")))

    def test_uninstall_after_a_failure_removes_the_password(self):
        self.remove_eva_in_a_run_that_fails()
        self.installer().uninstall(yes=True)
        self.assertFalse([name for name in self.system.stored if "web-user" in name])

    def test_uninstall_removes_the_passwords(self):
        self.run_with(USERS, USER_PASSWORDS)
        self.installer().uninstall(yes=True)
        self.assertFalse([name for name in self.system.stored if "web-user" in name])

    def test_the_questions(self):
        self.install()
        # Type of the database stays. RabbitMQ, IBM MQ, variables, port, administrator, users, roles, branding, continue.
        terminal = FakeTerminal([""] * 6 + ["Admin", "a$", "anna eva", "boss", "operator", "", "", "y"], ["", "one", "one", "two", "two"])
        self.installer(terminal).install()
        self.assertEqual(([], []), (terminal.lines, terminal.passwords))
        for text in ("two web UI users have the name admin", "a user name has", "use viewer or operator or admin"):
            self.assertIn(text, terminal.output())
        self.assertRegex(self.system.roles[-1][2]["omb_config"], r'(?s)"anna".*\[operator\].*"eva".*\[viewer\]')
        for replies, users in ((["", "", ""], ["anna", "eva"]), (["eva", "admin"], ["eva"]), (["none"], [])):
            terminal = FakeTerminal([""] * 6 + replies + ["", "y"], [""] * (1 + len(users)))
            self.installer(terminal).install()
            self.assertEqual(([], []), (terminal.lines, terminal.passwords))
            self.assertEqual(users, list(Answers.parse(self.state_file("answers.ini")).users))

    def test_the_questions_find_a_user_with_other_capital_letters(self):
        self.run_with(USERS, USER_PASSWORDS)
        terminal = FakeTerminal([""] * 6 + ["Anna Eva.Smith", "", "", "", "y"], ["", "", ""])
        self.installer(terminal).install()
        self.assertEqual("operator", Answers.parse(self.state_file("answers.ini")).users["Anna"]["role"])
        self.assertNotIn("REMOVE these users", terminal.output())


SETTINGS = """# comment
omb:
  branding:
    title: "ACME: # Hub"
    logo: "logo.svg"   # the logo
    show-title-with-logo: false
    colors: {primary: "#c8102e"}
    font:
      family: Inter
      regular: inter.woff2
    footer:
      links:
        - label: Support
          url: https://support.example
      logo-dark: 'group.svg'
    login:
      welcome-text: |-
        logo: not-a-setting.svg
        ../../x: y
    favicon:   # not set
"""


def write_branding(folder, settings="omb:\n  branding:\n    logo: logo.svg\n", **files):
    """A branding folder. files: name without the point -> content."""
    os.makedirs(folder, exist_ok=True)
    for name, content in dict({"branding.yml": settings, "logo.svg": "<svg/>", "notes.txt": "x"}, **files).items():
        with open(os.path.join(folder, name), "w") as f:
            f.write(content)
    return folder


def make_certificate(folder, name="own", days=365, names="DNS:bridge01.example.com", options=("-nodes",)):
    """Writes a certificate and its key, as an administrator gets them. Gives the two paths."""
    paths = [os.path.join(folder, name + ending) for ending in (".crt", ".key")]
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-days", str(days), "-subj", "/CN=" + name, "-addext",
                    "subjectAltName=" + names, "-out", paths[0], "-keyout", paths[1], *options], check=True, capture_output=True)
    return paths


def text_of(path):
    with open(path) as f:
        return f.read().strip()


HTTPS = {"database": {"type": "container"}, "web": {"https": "yes", "port": "8443"}}


class CertificateTest(HostTest):
    """T-381: the certificate and the answers for HTTPS."""

    def answer_file(self, text):
        path = os.path.join(self.root, "answers.ini")
        with open(path, "w") as f:
            f.write("[database]\ntype = container\n[web]\n" + text)
        return omb_install.read_answers(path)

    def test_http_stays_without_the_new_line(self):
        answers = self.answer_file("")
        self.assertEqual(("no", "8080"), (answers.get("web", "https"), answers.get("web", "port")))
        # Version 0.6 stops at a key that it does not know.
        self.assertNotIn("http", answers.text())
        self.assertNotIn("certificate", Answers({"web": {"certificate-names": "a"}}).text())

    def test_https_has_its_own_default_port(self):
        self.assertEqual("8443", self.answer_file("https = yes\n").get("web", "port"))
        self.assertEqual("443", self.answer_file("https = yes\nport = 443\n").get("web", "port"))

    def test_wrong_answers(self):
        make_certificate(self.root)
        for text, message in (("https = on\n", "'on' is not correct"),
                              ("https = yes\ncertificate-names = a b\n", "'a b' is not correct"),
                              ("https = yes\ncertificate-names = a\\nb;x\n", "is not correct"),
                              ("https = yes\ncertificate = own.crt\n", r"missing answers: \[web\] certificate-key"),
                              ("https = yes\ncertificate-key = own.key\n", r"missing answers: \[web\] certificate"),
                              ("certificate = own.crt\ncertificate-key = own.key\n", "needs https = yes"),
                              ("https = yes\ncertificate = no.crt\ncertificate-key = own.key\n", "certificate: cannot read .*no.crt")):
            with self.subTest(text), self.assertRaisesRegex(InstallError, message):
                self.answer_file(text).complete()

    def test_your_own_certificate(self):
        certificate, key = make_certificate(self.root)
        answers = self.answer_file("https = yes\ncertificate = own.crt\ncertificate-key = own.key\n")
        self.assertEqual((text_of(certificate), text_of(key)), (answers.certificate, answers.certificate_key))
        self.assertNotIn("own", answers.text())

    def test_a_file_with_the_certificate_and_the_key(self):
        certificate, key = make_certificate(self.root)
        # A PKCS12 file that openssl changed to PEM has more lines before each block.
        self.write_root("both.pem", "Bag Attributes\n" + text_of(key) + "\nsubject=CN = own\n" + text_of(certificate) + "\n")
        answers = self.answer_file("https = yes\ncertificate = both.pem\ncertificate-key = both.pem\n")
        self.assertEqual((text_of(certificate), text_of(key)), (answers.certificate, answers.certificate_key))

    def test_a_certificate_that_the_bridge_cannot_use_is_refused(self):
        make_certificate(self.root)
        make_certificate(self.root, "other")
        make_certificate(self.root, "locked", options=("-passout", "pass:secret"))
        make_certificate(self.root, "short", options=("-passout", "pass:x"))
        self.write_root("text.crt", "no certificate")
        self.write_root("text.key", "no key")
        for certificate, key, message in (("own", "other", "does not agree"), ("locked", "locked", "has a password"),
                                          ("short", "short", "has a password"),
                                          ("text", "own", "text.crt is not a PEM file with a certificate"), ("own", "text", "text.key is not a PEM file with a private key")):
            with self.subTest(message), self.assertRaisesRegex(InstallError, message):
                self.answer_file("https = yes\ncertificate = %s.crt\ncertificate-key = %s.key\n" % (certificate, key))
        now = time.time()
        for moment, message in ((now + 400 * 86400, "expired on"), (now - 86400, "not valid yet")):
            with mock.patch("omb_install.time.time", return_value=moment), self.assertRaisesRegex(InstallError, message):
                omb_install.check_certificate(text_of(os.path.join(self.root, "own.crt")), "")

    def test_the_names_of_a_certificate(self):
        path, _ = make_certificate(self.root, names="DNS:*.Example.com,IP:10.0.0.1,IP:2001:db8::1")
        info = omb_install.Certificate(text_of(path))
        for name, expected in (("a.example.com", True), ("a.b.example.com", False), ("10.0.0.1", True),
                               ("2001:0DB8:0::1", True), ("10.0.0.2", False), ("example.com", False)):
            self.assertIs(expected, info.has_name(name), name)

    def test_the_self_signed_certificate(self):
        certificate, key = self.installer().new_certificate(["bridge01.example.com", "10.1.2.3", "2001:db8::7", "*.example.org"])
        info = omb_install.Certificate(certificate)
        self.assertEqual(["bridge01.example.com", "10.1.2.3", "2001:db8::7", "*.example.org"], info.names)
        self.assertTrue(info.by_installer)
        self.assertIn(info.days(), (824, 825))
        text = subprocess.run(["openssl", "x509", "-noout", "-text"], input=certificate, capture_output=True, text=True).stdout
        self.assertIn("CA:FALSE", text)
        self.assertEqual(1, text.count("Basic Constraints"))
        self.assertIn("TLS Web Server Authentication", text)
        shown = subprocess.run(["openssl", "x509", "-noout", "-fingerprint", "-sha256"], input=certificate, capture_output=True, text=True).stdout
        self.assertEqual(shown.strip().split("=")[1], info.fingerprint())
        self.assertTrue(key.startswith("-----BEGIN PRIVATE KEY-----"))

    def test_a_long_host_name(self):
        name = "a" * 60 + ".example.com"
        self.assertEqual([name], omb_install.Certificate(self.installer().new_certificate([name])[0]).names)


class HttpsTest(HostTest):
    """T-382: HTTPS on the bridge host."""

    def own(self, **options):
        certificate, key = make_certificate(self.root, **options)
        answers = Answers(HTTPS)
        omb_install.read_certificate(answers, "", certificate, key)
        return answers

    def run_install(self, answers, given=None):
        self.installer().install(answers, given or {}, yes=True)
        return self.system.roles[-1]

    def questions(self, *lines):
        """A run with questions. The lines are the answers from HTTPS to the administrator."""
        terminal = FakeTerminal(["", "", ""] + list(lines) + ["", "", "", "y"], [""])
        self.installer(terminal).install()
        self.assertEqual([], terminal.lines)
        return self.system.roles[-1]

    def test_a_self_signed_certificate(self):
        self.system.address.append("bad address")
        cmd, env, variables, passwords = self.install(HTTPS)
        info = omb_install.Certificate(variables["omb_web_certificate"])
        self.assertEqual(["bridge01.example.com", "10.1.2.3", "2001:db8::7"], info.names)
        self.assertEqual(8443, variables["omb_http_port"])
        self.assertIn("PRIVATE KEY", passwords["web_certificate_key"])
        self.assertNotIn("PRIVATE KEY", json.dumps(variables) + " ".join(cmd) + self.state_file("answers.ini"))
        output = self.terminal.output()
        for text in ("https://bridge01.example.com:8443 (user admin)", info.fingerprint(), "/etc/omb/tls/web.crt",
                     "make a self-signed certificate for bridge01.example.com", "with no HTTP port"):
            self.assertIn(text, output)
        self.assertNotIn("WARN", output)

    def test_openssl_is_installed_only_when_it_is_necessary(self):
        self.install()
        self.assertNotIn("openssl", self.system.packages)
        self.install(HTTPS)
        self.assertIn("openssl", self.system.packages)
        self.system.packages.remove("openssl")
        self.install(HTTPS)
        self.assertNotIn("openssl", self.system.packages)

    def test_a_host_without_openssl_in_its_package_source(self):
        self.system.available = False
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.install(HTTPS)
        self.assertIn("package openssl is not installed", self.terminal.output())
        self.assertEqual([], self.system.roles)

    def test_the_certificate_stays_until_its_last_days_or_a_new_name(self):
        first = self.install(HTTPS)
        self.assertEqual(first[2:], self.install(HTTPS, {})[2:])
        web = dict(HTTPS["web"], **{"certificate-names": "omb.example.com, 10.9.9.9"})
        second = self.install({"database": {"type": "container"}, "web": web}, {})
        names = omb_install.Certificate(second[2]["omb_web_certificate"]).names
        self.assertEqual({"omb.example.com", "10.9.9.9"}, set(names) - {"bridge01.example.com", "10.1.2.3", "2001:db8::7"})
        # A certificate with too many names is also correct.
        self.assertEqual(second[2]["omb_web_certificate"], self.install(HTTPS, {})[2]["omb_web_certificate"])
        now = time.time()
        with mock.patch("omb_install.time.time", return_value=now + (825 - 60) * 86400):
            self.assertFalse(self.installer().status() is None)
            self.assertIn("To renew it, run: omb-install install", self.terminal.output())
            self.assertIsNone(self.installer().web_certificate(Answers(HTTPS)))

    def test_your_own_certificate(self):
        answers = self.own()
        _, _, variables, passwords = self.run_install(answers, {"ADMIN_PASSWORD": "a"})
        self.assertEqual((answers.certificate, answers.certificate_key), (variables["omb_web_certificate"], passwords["web_certificate_key"]))
        self.assertIn("use your certificate", self.terminal.output())
        self.assertNotIn("WARN", self.terminal.output())
        self.assertNotIn("self-signed", self.terminal.output())
        self.assertNotIn("openssl", self.system.packages)
        self.system.active = True
        self.assertTrue(self.installer().status())
        self.assertRegex(self.terminal.output(), r"HTTPS      your certificate, valid until 20")

    def test_warnings_for_your_own_certificate(self):
        self.run_install(self.own(days=20, names="DNS:other.example.com"), {"ADMIN_PASSWORD": "a"})
        self.assertRegex(self.terminal.output(), "valid for only (19|20) more days")
        self.assertIn("not for the name bridge01.example.com, but for other.example.com", self.terminal.output())

    def test_an_answer_file_without_a_certificate_replaces_yours(self):
        own = self.run_install(self.own(), {"ADMIN_PASSWORD": "a"})[2]["omb_web_certificate"]
        self.assertNotEqual(own, self.install(HTTPS, {})[2]["omb_web_certificate"])
        self.assertIn("REPLACE your certificate with a self-signed certificate", self.terminal.output())

    def test_the_way_from_http_to_https_and_back(self):
        self.install()
        self.assertIn("without encryption", self.terminal.output())
        self.install(HTTPS, {})
        self.assertIn(["firewall-cmd", "--permanent", "--remove-port=8080/tcp"], self.system.calls)
        _, _, variables, passwords = self.install(CONTAINER, {})
        self.assertEqual(("", ""), (variables["omb_web_certificate"], passwords["web_certificate_key"]))
        self.assertIn("REMOVE HTTPS", self.terminal.output())
        self.assertIn("http://bridge01.example.com:8080", self.terminal.output())

    def test_a_web_ui_with_a_different_certificate_gives_a_warning(self):
        self.system.on_role = lambda: setattr(self.system, "served", "")
        self.install(HTTPS)
        self.assertIn("does not show the certificate", self.terminal.output())

    def test_the_questions(self):
        # A new installation has HTTPS as the default.
        terminal = FakeTerminal(["2", "n", "n", "", "", "", "", "omb.example.com", "", "", "", "y"], ["a", "a"])
        self.installer(terminal).install()
        self.assertIn("HTTPS only (recommended)? [Y/n]", terminal.output())
        first = self.system.roles[-1]
        self.assertEqual(8443, first[2]["omb_http_port"])
        self.assertTrue(omb_install.Certificate(first[2]["omb_web_certificate"]).has_name("omb.example.com"))
        self.assertEqual(first[2:], self.questions("", "", "", "")[2:])
        # Your own certificate, after a wrong path.
        certificate, key = make_certificate(self.root)
        own = self.questions("", "", "/no/file", key, certificate, key)
        self.assertEqual(text_of(certificate), own[2]["omb_web_certificate"])
        self.assertEqual(own[2:], self.questions("", "", "")[2:])
        self.assertIn("keep your certificate", self.terminal.output())
        back = self.questions("", "", "self-signed", "none")
        self.assertFalse(omb_install.Certificate(back[2]["omb_web_certificate"]).has_name("omb.example.com"))
        self.assertEqual(8080, self.questions("n", "")[2]["omb_http_port"])
        self.assertIn("Port [8080]", self.terminal.output())

    def test_an_installation_with_http_keeps_it_as_the_default(self):
        self.install()
        self.assertEqual("", self.questions("", "")[2]["omb_web_certificate"])
        self.assertIn("HTTPS only (recommended)? [y/N]", self.terminal.output())

    def test_an_update_keeps_the_certificate(self):
        for answers in (Answers(HTTPS), self.own()):
            with self.subTest(own=bool(answers.certificate)):
                self.write_release("0.4.0")
                self.system.busy, self.system.active = set(), False
                shutil.rmtree(os.path.join(self.root, "var/lib/omb-installer"), ignore_errors=True)
                shutil.rmtree(os.path.join(self.root, "etc/containers"), ignore_errors=True)
                shutil.rmtree(os.path.join(self.root, "etc/omb"), ignore_errors=True)
                first = self.run_install(answers, {"ADMIN_PASSWORD": "a"})
                self.write_release("0.5.0")
                self.installer().check()
                self.assertIn("HTTPS with %s certificate" % ("your" if answers.certificate else "the self-signed"), self.terminal.output())
                # Also with a new address and in its last days.
                self.system.address = ["10.7.7.7"]
                with mock.patch("omb_install.time.time", return_value=time.time() + 340 * 86400):
                    self.installer().update(yes=True)
                self.assertNotIn("new self-signed", self.terminal.output())
                self.assertEqual(first[2]["omb_web_certificate"], self.system.roles[-1][2]["omb_web_certificate"])
                self.assertEqual(first[3], self.system.roles[-1][3])

    def test_an_update_without_the_key_changes_nothing(self):
        self.install(HTTPS)
        del self.system.stored["omb-web.tls-key"]
        self.write_release("0.5.0")
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.installer().update(yes=True)
        self.assertIn("certificate of the web UI or its key is missing", self.terminal.output())
        self.assertEqual(1, len(self.system.roles))

    def test_a_certificate_with_the_key_of_a_different_one_is_not_kept(self):
        # A run that stopped after the new certificate and before its key.
        first = self.install(HTTPS)
        key = text_of(make_certificate(self.root)[1])
        self.system.stored["omb-web.tls-key"] = key
        second = self.install(HTTPS, {})
        self.assertNotEqual(first[2]["omb_web_certificate"], second[2]["omb_web_certificate"])
        omb_install.check_certificate(second[2]["omb_web_certificate"], second[3]["web_certificate_key"])
        self.system.stored["omb-web.tls-key"] = key
        self.write_release("0.5.0")
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.installer().update(yes=True)
        self.assertIn("is missing, or they do not agree", self.terminal.output())
        self.assertEqual(2, len(self.system.roles))

    def test_the_plan_names_your_certificate_without_its_key(self):
        self.run_install(self.own(), {"ADMIN_PASSWORD": "a"})
        self.system.stored["omb-web.tls-key"] = text_of(make_certificate(self.root)[1])
        self.installer().status()
        self.assertIn("its key is missing, or they do not agree", self.terminal.output())
        self.questions("", "", "", "")
        self.assertIn("The key of your certificate is missing or does not agree with it", self.terminal.output())
        self.assertIn("REPLACE your certificate with a self-signed certificate", self.terminal.output())

    def test_a_variable_of_version_0_6_does_not_replace_the_key(self):
        _, env, _, passwords = self.install(dict(HTTPS), {"ADMIN_PASSWORD": "a", "WEB_TLS_KEY": "old"}, {"WEB_TLS_KEY": ""})
        self.assertEqual("old", passwords["secrets"]["WEB_TLS_KEY"])
        self.assertEqual("old", self.system.stored["omb-web-tls-key"])
        self.assertIn("PRIVATE KEY", self.system.stored["omb-web.tls-key"])
        # Without it, Ansible writes the passwords and the key to a temporary file for each module.
        self.assertEqual("True", env["ANSIBLE_PIPELINING"])
        self.installer().uninstall(yes=True)
        self.assertEqual({"omb-db-password"}, set(self.system.stored))

    def test_uninstall_removes_the_key(self):
        first = self.install(HTTPS)
        self.installer().uninstall(yes=True)
        self.assertEqual({"omb-db-password"}, set(self.system.stored))
        self.assertTrue(os.path.exists(os.path.join(self.root, "etc/omb/tls/web.crt")))
        self.assertNotEqual(first[2]["omb_web_certificate"], self.install(HTTPS)[2]["omb_web_certificate"])


class BrandingFilesTest(unittest.TestCase):
    """T-322: the installer examines the branding folder before the first change."""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = folder.name

    def test_the_settings_that_name_a_file(self):
        self.assertEqual({"omb.branding.logo": ("logo.svg", 512), "omb.branding.font.regular": ("inter.woff2", 1024),
                          "omb.branding.footer.logo-dark": ("group.svg", 512)}, omb_install.branding_files(SETTINGS))
        self.assertEqual({"omb.branding.logoDark": ("a.png", 512)}, omb_install.branding_files("omb.branding:\n  logoDark: a.png\n"))

    def test_the_example_of_the_repository(self):
        with open(os.path.join(HERE, "..", "..", "..", "config", "branding-example.yml"), encoding="utf-8") as f:
            names = {name for name, _ in omb_install.branding_files(f.read()).values()}
        self.assertEqual(set(os.listdir(os.path.join(HERE, "..", "..", "..", "dev", "branding-example"))), names)

    def test_only_the_named_files_are_read(self):
        write_branding(self.folder)
        self.assertEqual({"branding.yml", "logo.svg"}, set(omb_install.read_branding(self.folder)))

    def test_problems_name_the_cause(self):
        for settings, message in (
                ("omb:\n  branding:\n    favicon: icon.png\n", r"icon.png, the file of omb.branding.favicon \(No such file"),
                ("omb:\n  branding:\n    logo: ../logo.svg\n", "line 3: omb.branding.logo must be the name of a file"),
                ("omb:\n  branding:\n    logo: ${X}\n", "must be the name of a file"),
                ("omb:\n  branding:\n    footer: {logo: logo.svg}\n", "on its own line"),
                ("omb:\n  routes: []\n", "line 2: only settings below omb.branding are possible, not omb.routes"),
                ("spring:\n  main: x\n", "not spring"),
                ("omb:\n  branding:\n    custom-css: big.css\n", "big.css has more than 256 KB")):
            with self.subTest(settings), self.assertRaisesRegex(InstallError, message):
                omb_install.read_branding(write_branding(self.folder, settings, **{"big.css": "x" * (256 * 1024 + 1)}))
        with self.assertRaisesRegex(InstallError, "cannot read .*branding.yml"):
            omb_install.read_branding(os.path.join(self.folder, "missing"))

    def test_the_folder_is_relative_to_the_answer_file(self):
        write_branding(os.path.join(self.folder, "brand"))
        path = os.path.join(self.folder, "answers.ini")
        with open(path, "w") as f:
            f.write("[branding]\nfolder = brand\n")
        self.assertEqual({"branding.yml", "logo.svg"}, set(omb_install.read_answers(path).branding))


class BrandingTest(HostTest):
    """T-323: the branding on a Linux host."""

    FILES = {"branding.yml": b"omb:\n  branding:\n    logo: logo.svg\n", "logo.svg": b"<svg/>"}

    def branded(self):
        answers = Answers(CONTAINER)
        answers.branding = dict(self.FILES)
        self.installer().install(answers, {"ADMIN_PASSWORD": "a"}, yes=True)

    def test_the_role_gets_the_files(self):
        self.branded()
        self.assertEqual(self.FILES, self.system.branding)
        self.assertIn("write the branding of the web UI to /etc/omb/branding", self.terminal.output())
        self.assertEqual(self.FILES, self.installer().saved_branding())
        # Version 0.4 does not know the section, and it can be the target of --allow-older.
        self.assertNotIn("branding", self.state_file("answers.ini"))

    def test_an_answer_file_without_a_folder_removes_the_branding(self):
        self.branded()
        self.install(given={})
        self.assertIn("REMOVE the branding", self.terminal.output())
        self.assertEqual({}, self.system.branding)

    def test_the_questions_keep_change_and_remove_the_branding(self):
        folder = write_branding(os.path.join(self.root, "brand"), **{"logo.svg": "<svg>new</svg>"})
        self.branded()
        for replies, expected in (([""], b"<svg/>"), (["/missing", folder], b"<svg>new</svg>"), (["none"], None)):
            terminal = FakeTerminal([""] * 7 + replies + ["y"], [""])
            self.installer(terminal).install()
            self.assertEqual([], terminal.lines)
            self.assertEqual(expected, self.system.branding.get("logo.svg"))
            self.assertEqual("/missing" in replies, "cannot read /missing/branding.yml" in terminal.output())

    def test_an_update_keeps_the_branding_also_after_a_failure(self):
        self.branded()
        self.write_release("0.5.0")
        self.system.role_code = 2
        self.system.on_role = lambda: self.write_root("etc/omb/branding/logo.svg", "damaged")
        with self.assertRaisesRegex(InstallError, "0.4.0 runs again"):
            self.installer().update(yes=True)
        self.assertEqual(self.FILES, self.installer().saved_branding())
        self.system.role_code, self.system.on_role = 0, None
        self.installer().update(yes=True)
        self.assertEqual(self.FILES, self.system.branding)

    def test_uninstall_keeps_the_branding_with_the_data(self):
        self.branded()
        self.installer().uninstall(yes=True)
        self.assertEqual(self.FILES, self.installer().saved_branding())


class OfflineTest(HostTest):
    """T-288: the offline archive."""

    def setUp(self):
        super().setUp()
        os.makedirs(os.path.join(self.release_folder, "images"))
        images = {}
        for key, name, tag in (("bridge", "ghcr.io/tokitaari/omb", "0.4.0"), ("postgres", "docker.io/library/postgres", "18.7")):
            with open(os.path.join(self.release_folder, "images", key + ".tar"), "wb") as f:
                f.write(key.encode())
            images[key] = {"name": name, "tag": tag, "digest": DIGEST, "file": "images/%s.tar" % key,
                           "sha256": hashlib.sha256(key.encode()).hexdigest()}
        self.write_release(offline="amd64", images=images)

    def test_the_images_come_from_the_archive(self):
        _, _, variables, _ = self.install()
        self.assertEqual(("0.4.0", "docker.io/library/postgres:18.7"), (variables["omb_version"], variables["omb_postgres_image"]))
        self.assertEqual(2, len([c for c in self.system.calls if c[:2] == ["podman", "load"]]))
        self.assertFalse([c for c in self.system.calls if c[:2] == ["podman", "pull"]])

    def test_a_damaged_image_stops(self):
        with open(os.path.join(self.release_folder, "images", "bridge.tar"), "ab") as f:
            f.write(b"x")
        with self.assertRaisesRegex(InstallError, "images/bridge.tar is damaged"):
            self.install()
        self.assertEqual([], self.system.roles)

    def test_the_processor_type_must_agree(self):
        self.system.arch = "aarch64"
        with self.assertRaises(InstallError):
            self.installer().check()
        self.assertIn("has amd64 images, but the host needs arm64", self.terminal.output())


class StatusTest(HostTest):
    """T-289: the status."""

    def test_nothing_installed(self):
        self.assertFalse(self.installer().status())

    def test_an_installation(self):
        self.install()
        self.write_root("var/lib/omb/backup/omb-2026-12-22.dump", "x")
        self.assertTrue(self.installer().status())
        self.assertIn("Version    0.4.0 (installed", self.terminal.output())
        self.assertRegex(self.terminal.output(), r"Last dump  20\d\d-")
        self.system.http["readiness"] = 503
        self.assertFalse(self.installer().status())
        self.system.http["readiness"], self.system.active = 200, False
        self.assertFalse(self.installer().status())


class UpdateTest(HostTest):
    """T-299: update makes a dump, installs the new version, and goes back after a failure."""

    OLD = "ghcr.io/tokitaari/omb:0.4.0@" + DIGEST
    NEW = "ghcr.io/tokitaari/omb:0.5.0@" + DIGEST

    def setUp(self):
        super().setUp()
        self.first = self.install({"database": {"type": "container"}, "rabbitmq": {"enabled": "yes", "host": "r"}},
                                  {"ADMIN_PASSWORD": "a", "RABBITMQ_PASSWORD": "r"})
        self.system.calls.clear()
        self.write_release("0.5.0")

    def update(self, **options):
        self.installer().update(yes=True, **options)

    def state(self):
        return json.loads(self.state_file("state.json"))

    def unit(self):
        return self.system.read("etc/containers/systemd/omb.container")

    def commands(self):
        return [" ".join(c) for c in self.system.calls]

    def dumps(self):
        folder = os.path.join(self.root, "var/lib/omb/backup")
        return sorted(os.listdir(folder)) if os.path.isdir(folder) else []

    def test_the_new_version_with_the_same_settings_and_passwords(self):
        self.update()
        _, _, variables, passwords = self.system.roles[-1]
        self.assertEqual("0.5.0@" + DIGEST, variables["omb_version"])
        self.assertEqual(self.first[3], passwords)
        self.assertEqual(self.first[2]["omb_environment"], variables["omb_environment"])
        self.assertEqual(("0.5.0", "0.5.0", "installed"), tuple(self.state()[k] for k in ("version", "completed", "status")))
        self.assertIn("http://bridge01.example.com:8080", self.terminal.output())

    def test_the_download_comes_before_the_stop_and_the_dump_after_it(self):
        self.update()
        commands = self.commands()
        order = [commands.index("podman pull -q " + self.NEW), commands.index("systemctl stop omb.service"),
                 next(i for i, c in enumerate(commands) if "pg_dump" in c)]
        self.assertEqual(sorted(order), order)
        name, = self.dumps()
        self.assertRegex(name, r"^before-update-from-0\.4\.0-to-0\.5\.0-\d{8}-\d{6}\.dump$")
        self.assertIn(name, self.terminal.output())

    def test_a_failed_update_goes_back(self):
        before = self.unit()
        self.system.role_code = 2
        # The new version also adds a unit that the old version does not know.
        self.system.on_role = lambda: self.write_root("etc/containers/systemd/omb-postgres-new.container", "Image=x\n")
        with self.assertRaisesRegex(InstallError, "0.5.0 failed.*0.4.0 runs again"):
            self.update()
        self.assertEqual(before, self.unit())
        self.assertFalse(os.path.exists(os.path.join(self.root, "etc/containers/systemd/omb-postgres-new.container")))
        self.assertTrue(self.system.active)
        self.assertEqual(("0.4.0", "installed"), (self.state()["completed"], self.state()["status"]))
        self.assertEqual(1, len(self.dumps()))
        # The installer does not restore the dump by itself.
        self.assertFalse([c for c in self.commands() if "pg_restore" in c and "--list" not in c])
        self.system.role_code, self.system.on_role = 0, None
        self.update()
        self.assertEqual("0.5.0", self.state()["completed"])

    def test_ctrl_c_goes_back(self):
        def stop():
            raise KeyboardInterrupt
        self.system.on_role = stop
        with self.assertRaisesRegex(InstallError, "0.4.0 runs again"):
            self.update()
        self.assertIn("0.4.0", self.unit())

    def test_a_dump_that_fails_changes_no_file(self):
        before = self.unit()
        self.system.dump_code = 1
        with self.assertRaisesRegex(InstallError, "no space left.*0.4.0 runs again"):
            self.update()
        self.assertEqual((before, 1, []), (self.unit(), len(self.system.roles), self.dumps()))
        self.assertTrue(self.system.active)

    def test_an_interrupted_update_keeps_the_files_of_the_old_version(self):
        # The old version does not start after the failure, for example because of a full disk.
        self.system.role_code = 2
        self.system.broken.add(self.OLD)
        with self.assertRaisesRegex(InstallError, "0.4.0 does not start"):
            self.update()
        self.assertEqual("updating", self.state()["status"])
        # A power failure can also leave the files of the new version.
        self.write_root("etc/containers/systemd/omb.container", "Image=%s\n" % self.NEW)
        self.system.broken.clear()
        with self.assertRaisesRegex(InstallError, "0.4.0 runs again"):
            self.update()
        self.assertIn(self.OLD, self.unit())

    def test_the_same_version_changes_nothing(self):
        self.write_release("0.4.0")
        self.update()
        self.assertIn("0.4.0 is already installed", self.terminal.output())
        self.assertEqual(1, len(self.system.roles))

    def test_an_older_version_needs_an_option(self):
        self.write_release("0.10.0")
        self.update()
        self.write_release("0.9.0")
        with self.assertRaisesRegex(InstallError, "--allow-older"):
            self.update()
        self.update(allow_older=True)
        self.assertEqual("0.9.0", self.state()["completed"])

    def test_a_different_major_version_of_postgresql_is_refused(self):
        self.write_release("0.5.0", postgres="19.1")
        with self.assertRaisesRegex(InstallError, "PostgreSQL 18.*PostgreSQL 19"):
            self.update()
        self.write_release("0.5.0", postgres="18.9")
        self.update()
        self.assertEqual("18.9", self.state()["postgres"])

    def test_without_the_old_image_nothing_changes(self):
        self.system.images.remove(self.OLD)
        with self.assertRaisesRegex(InstallError, "Nothing changed"):
            self.update()
        self.assertIn("podman pull " + self.OLD, self.terminal.output())
        self.assertTrue(self.system.active)

    def test_without_an_installation_or_a_yes(self):
        with self.assertRaisesRegex(InstallError, "add --yes"):
            self.installer().update()
        terminal = FakeTerminal(["n"])
        self.installer(terminal).update()
        self.assertIn("Nothing changed.", terminal.output())
        self.assertEqual(1, len(self.system.roles))
        self.setUp()
        os.remove(os.path.join(self.root, "var/lib/omb-installer/state.json"))
        with self.assertRaisesRegex(InstallError, "without this installer"):
            self.update()

    def test_check_tells_that_an_update_is_possible(self):
        self.installer().check()
        self.assertIn("omb-install update", self.terminal.output())


class UpdateExternalTest(HostTest):
    """T-299: the installer makes no dump of an external database."""

    def test_a_note_and_no_dump(self):
        self.install({"database": {"url": "jdbc:postgresql://db/omb"}}, {"ADMIN_PASSWORD": "a", "DB_PASSWORD": "d"})
        self.write_release("0.5.0")
        self.installer().update(yes=True)
        self.assertIn("makes no dump of the external database", self.terminal.output())
        self.assertFalse([c for c in self.system.calls if "pg_dump" in c])
        self.assertEqual("d", self.system.roles[-1][3]["database_password"])


class UninstallTest(HostTest):
    """T-300: uninstall keeps the data, or deletes it after a second confirmation."""

    def setUp(self):
        super().setUp()
        self.install({"database": {"type": "container"}, "rabbitmq": {"enabled": "yes", "host": "r"}},
                     {"ADMIN_PASSWORD": "a", "RABBITMQ_PASSWORD": "r"})
        self.write_root("var/lib/omb/backup/omb-1.dump", "x")
        self.write_root("etc/omb/tls/ca.crt", "x")
        self.write_root("etc/containers/systemd/omb-other.container", "Image=other\n")
        self.system.images.add("docker.io/library/other:1")
        self.system.stored["other"] = "o"

    def exists(self, name):
        return os.path.exists(os.path.join(self.root, name))

    def test_the_data_stays(self):
        self.installer().uninstall(yes=True)
        self.assertFalse(self.system.active)
        for name in ("omb.container", "omb.network", "omb-postgres.container", "omb-postgres.volume"):
            self.assertFalse(self.exists("etc/containers/systemd/" + name), name)
        self.assertFalse(self.exists("etc/systemd/system/omb-postgres-backup.timer"))
        self.assertTrue(self.exists("etc/containers/systemd/omb-other.container"))
        self.assertEqual({"omb-db-password", "other"}, set(self.system.stored))
        self.assertEqual(({"omb-postgres"}, set(), set()), (self.system.volumes, self.system.networks, self.system.containers))
        self.assertEqual({"docker.io/library/other:1"}, self.system.images)
        self.assertTrue(self.exists("etc/omb/tls/ca.crt") and self.exists("var/lib/omb/backup/omb-1.dump"))
        self.assertIn(["firewall-cmd", "--permanent", "--remove-port=8080/tcp"], self.system.calls)
        self.assertFalse(self.installer().status())
        self.assertIn("The data of version 0.4.0 is still on this host", self.terminal.output())

    def test_after_an_update_the_old_images_also_go_away(self):
        self.write_release("0.5.0", postgres="18.8")
        self.installer().update(yes=True)
        self.assertEqual(5, len(self.system.images))
        self.installer().uninstall(yes=True)
        self.assertEqual({"docker.io/library/other:1"}, self.system.images)

    def test_a_new_installation_uses_the_kept_database(self):
        password = self.system.stored["omb-db-password"]
        self.installer().uninstall(yes=True)
        self.system.busy.clear()
        with self.assertRaisesRegex(InstallError, "missing passwords: ADMIN_PASSWORD"):
            self.install(given={})
        for version, postgres, message in (("0.3.9", "18.7", "0.4.0 or later"), ("0.5.0", "19.1", "PostgreSQL 19")):
            self.write_release(version, postgres=postgres)
            with self.assertRaisesRegex(InstallError, message):
                self.install()
        self.write_release("0.5.0")
        self.assertEqual(password, self.install()[3]["database_password"])
        self.assertEqual("0.5.0", json.loads(self.state_file("state.json"))["completed"])

    def test_delete_data_needs_the_word(self):
        terminal = FakeTerminal(["y", "yes"])
        self.installer(terminal).uninstall(delete_data=True)
        self.assertIn("Nothing changed.", terminal.output())
        self.assertTrue(self.system.active)
        with self.assertRaisesRegex(InstallError, "needs a terminal"):
            self.installer().uninstall(yes=True, delete_data=True)
        self.assertTrue(self.system.active)

    def test_the_word_to_type_is_clear(self):
        terminal = FakeTerminal(["y", "no"])
        self.installer(terminal).uninstall(delete_data=True)
        self.assertIn("\n  You cannot undo this.", terminal.text)
        self.assertIn('  To delete the data, type "delete" and push Enter: ', terminal.text)
        self.assertEqual("Nothing changed.", terminal.text[-1])

    def test_the_word_to_type_is_bold_and_red_only_in_a_terminal(self):
        with mock.patch.object(omb_install.sys, "stdout", mock.Mock(isatty=lambda: True)):
            with mock.patch.dict(os.environ, {"TERM": "xterm"}, clear=True):
                self.assertEqual("\033[1;31mdelete\033[0m", omb_install.highlight("delete"))
            for environ in ({"TERM": "dumb"}, {"TERM": "xterm", "NO_COLOR": "1"}, {}):
                with mock.patch.dict(os.environ, environ, clear=True):
                    self.assertEqual("delete", omb_install.highlight("delete"))
        with mock.patch.object(omb_install.sys, "stdout", io.StringIO()):
            self.assertEqual("delete", omb_install.highlight("delete"))

    def test_delete_data_removes_everything(self):
        terminal = FakeTerminal(["y", "delete"])
        self.installer(terminal).uninstall(delete_data=True)
        self.assertEqual((set(), {"other": "o"}), (self.system.volumes, self.system.stored))
        for name in ("etc/omb", "var/lib/omb", "var/lib/omb-installer", "var/log/omb-installer.log"):
            self.assertIn("/" + name, terminal.output())
            self.assertFalse(self.exists(name), name)
        self.system.busy.clear()
        self.install()

    def test_the_data_can_be_deleted_later(self):
        self.installer().uninstall(yes=True)
        self.installer(FakeTerminal(["y", "delete"])).uninstall(delete_data=True)
        self.assertEqual(set(), self.system.volumes)
        self.assertFalse(self.exists("etc/omb"))

    def test_a_step_that_fails_can_be_repeated(self):
        run = self.system.run
        self.system.run = lambda cmd, **k: Result(1, stderr="network is in use") if cmd[1:3] == ["network", "rm"] else run(cmd, **k)
        with self.assertRaisesRegex(InstallError, "network is in use.*uninstall again"):
            self.installer().uninstall(yes=True)
        self.system.run = run
        self.installer().uninstall(yes=True)
        self.assertEqual("uninstalled", json.loads(self.state_file("state.json"))["status"])

    def test_nothing_to_remove(self):
        self.installer(FakeTerminal(["y", "delete"])).uninstall(delete_data=True)
        with self.assertRaisesRegex(InstallError, "nothing on this host"):
            self.installer().uninstall(yes=True)
        self.write_root("etc/omb/application.yml", "omb: {}\n")
        with self.assertRaisesRegex(InstallError, "without this installer"):
            self.installer().uninstall(yes=True)

    def test_an_external_database_stays(self):
        self.setUp()
        self.installer(FakeTerminal(["y", "delete"])).uninstall(delete_data=True)
        self.system.busy.clear()
        self.install({"database": {"url": "jdbc:postgresql://db/omb"}}, {"ADMIN_PASSWORD": "a", "DB_PASSWORD": "d"})
        terminal = FakeTerminal(["y", "delete"])
        self.installer(terminal).uninstall(delete_data=True)
        self.assertIn("The external database stays", terminal.output())
        self.assertEqual({"other"}, set(self.system.stored))


class FakeSsh:
    """Records the ssh commands. The host gives a folder for the copy."""

    def __init__(self, sudo_password=False, code=0):
        self.sudo_password, self.code, self.commands, self.inputs, self.files = sudo_password, code, [], [], []

    def __call__(self, cmd, stdin=None, stdout=None, stderr=None, input=None):
        self.commands.append(cmd)
        remote = cmd[-1]
        if "mktemp" in remote:
            with tarfile.open(fileobj=stdin, mode="r|") as tar:
                self.files = [(m.name, m.uid, m.uname) for m in tar]
            return Result(stdout=b"/var/tmp/omb-installer.Ab12Cd34\n")
        if remote == "sudo -n true":
            return Result(1 if self.sudo_password else 0)
        if input is not None:
            self.inputs.append((remote, input.decode()))
        return Result(self.code if "omb-install " in remote else 0)

    def remote(self, text):
        return [c for c in self.commands if text in c[-1]]


class RemoteTest(HostTest):
    """T-290: the installer copies itself to the bridge host and runs there."""

    def setUp(self):
        super().setUp()
        os.makedirs(os.path.join(self.release_folder, "images"))
        for name in ("omb-install", "images/bridge.tar", "._omb-install"):
            open(os.path.join(self.release_folder, name), "w").close()

    def execute(self, ssh, *args, terminal=None, **kwargs):
        remote = omb_install.Remote(omb_install.Release(self.release_folder), "bridge01", "admin", 2222,
                                    terminal or FakeTerminal(), ssh)
        return remote.execute(*args, **kwargs)

    def test_with_questions_in_the_terminal(self):
        ssh = FakeSsh(code=1)
        self.assertEqual(1, self.execute(ssh, "install"))
        run = ssh.remote("omb-install install")[0]
        self.assertIn("-t", run)
        self.assertEqual("admin@bridge01", run[-2])
        self.assertEqual("sudo sh /var/tmp/omb-installer.Ab12Cd34/omb-install install", run[-1])
        self.assertEqual({"omb-install", "release.json", "images", "images/bridge.tar"}, {f[0] for f in ssh.files})
        self.assertEqual({(0, "")}, {f[1:] for f in ssh.files})
        # Also after a failure, the folder goes away.
        self.assertTrue(ssh.remote("rm -rf -- /var/tmp/omb-installer.Ab12Cd34"))

    def test_the_branding_goes_to_the_host(self):
        answers = Answers(CONTAINER)
        answers.branding = {"branding.yml": b"omb:\n", "logo.svg": b"<svg/>"}
        ssh = FakeSsh()
        self.assertEqual(0, self.execute(ssh, "install", answers, {}, True))
        self.assertLess({"branding/branding.yml", "branding/logo.svg"}, {f[0] for f in ssh.files})
        self.assertIn("[branding]\nfolder = branding\n", dict(ssh.inputs)[ssh.remote("answers.ini")[0][-1]])

    # T-383
    def test_your_certificate_goes_to_the_host_and_the_key_only_through_the_input(self):
        certificate, key = make_certificate(self.root)
        answers = Answers(HTTPS)
        omb_install.read_certificate(answers, "", certificate, key)
        # The files of the user can be in the folder of the installer.
        for name in ("own.key", "tls/own.key", "passwords/admin", "answers.ini"):
            path = os.path.join(self.release_folder, name)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            shutil.copy(key, path)
        ssh = FakeSsh()
        self.assertEqual(0, self.execute(ssh, "install", answers, {"ADMIN_PASSWORD": "a"}, True))
        names = {f[0] for f in ssh.files}
        self.assertIn("certificate/web.crt", names)
        self.assertEqual([], [n for n in names if n.endswith(".key") or n.startswith("passwords") or n == "answers.ini"])
        sent = dict(ssh.inputs)
        text = sent[ssh.remote("answers.ini")[0][-1]]
        self.assertIn("certificate = certificate/web.crt\ncertificate-key = -\n", text)
        self.assertNotIn("PRIVATE KEY", text)
        self.assertNotIn("PRIVATE KEY", " ".join(sum(ssh.commands, [])))
        self.assertIn(json.dumps(answers.certificate_key), sent[ssh.remote("--passwords-stdin")[0][-1]])
        # The host reads these answers.
        os.makedirs(os.path.join(self.root, "certificate"))
        shutil.copy(certificate, os.path.join(self.root, "certificate/web.crt"))
        self.write_root("answers.ini", text)
        on_host = omb_install.read_answers(os.path.join(self.root, "answers.ini"))
        on_host.complete()
        self.assertEqual((answers.certificate, ""), (on_host.certificate, on_host.certificate_key))
        with contextlib.redirect_stderr(io.StringIO()) as error, mock.patch("omb_install.Release"):
            self.assertEqual(1, omb_install.main(["install", "--answers", os.path.join(self.root, "answers.ini"), "--yes"]))
        self.assertIn("give the path of a file", error.getvalue())

    def copy_command(self):
        ssh = FakeSsh()
        self.execute(ssh, "check")
        return ssh.remote("mktemp")[0][-1]

    def run_on_minimal_host(self, stream):
        """Runs the copy command with only the programs of a minimal RHEL system, thus without tar."""
        with tempfile.TemporaryDirectory() as programs:
            os.symlink(sys.executable, os.path.join(programs, "python3"))
            for name in ("mktemp", "rm"):
                os.symlink(shutil.which(name, path=os.defpath), os.path.join(programs, name))
            before = set(glob.glob("/var/tmp/omb-installer.*"))
            result = subprocess.run([shutil.which("sh"), "-c", self.copy_command()], input=stream,
                                    env={"PATH": programs}, capture_output=True)
            created = set(glob.glob("/var/tmp/omb-installer.*")) - before
        for folder in created:
            self.addCleanup(shutil.rmtree, folder, ignore_errors=True)
        return result, created

    def test_the_host_needs_no_tar(self):
        stream = io.BytesIO()
        omb_install.Remote(omb_install.Release(self.release_folder), "bridge01", "admin", 22, FakeTerminal(),
                           FakeSsh()).archive(stream, images=True)
        result, created = self.run_on_minimal_host(stream.getvalue())
        self.assertEqual((0, b""), (result.returncode, result.stderr))
        folder = result.stdout.decode().strip()
        self.assertEqual({folder}, created)
        self.assertEqual(0o700, os.stat(folder).st_mode & 0o777)
        self.assertEqual({"omb-install", "release.json", "images"}, set(os.listdir(folder)))
        self.assertTrue(os.path.exists(os.path.join(folder, "images", "bridge.tar")))

    def test_a_copy_that_fails_leaves_no_folder(self):
        result, created = self.run_on_minimal_host(b"no archive")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual((b"", set()), (result.stdout, created))

    def test_check_and_status_do_not_copy_the_images(self):
        for command in ("check", "status"):
            ssh = FakeSsh()
            self.execute(ssh, command)
            self.assertFalse([f for f in ssh.files if f[0].startswith("images")])

    def test_passwords_go_only_through_the_input(self):
        answers = Answers({"database": {"type": "container"}, "web": {"admin-password-file": "/home/x/admin.txt"}})
        ssh = FakeSsh(sudo_password=True)
        self.assertEqual(0, self.execute(ssh, "install", answers, {"ADMIN_PASSWORD": "admin-secret"}, True,
                                         terminal=FakeTerminal(passwords=["sudo-secret"])))
        self.assertNotIn("secret", json.dumps(ssh.commands))
        (_, copied), (run, data) = ssh.inputs
        self.assertNotIn("admin.txt", copied)
        self.assertIn("sudo -S -p '' sh ", run)
        self.assertIn("--yes --passwords-stdin", run)
        self.assertEqual(["sudo-secret", {"ADMIN_PASSWORD": "admin-secret"}],
                         [data.split("\n")[0], json.loads(data.split("\n")[1])])

    def test_sudo_without_password(self):
        ssh = FakeSsh()
        self.execute(ssh, "install", Answers(CONTAINER), {"ADMIN_PASSWORD": "a"}, True, terminal=FakeTerminal(interactive=False))
        self.assertIn("sudo -n sh ", ssh.inputs[-1][0])
        self.assertEqual({"ADMIN_PASSWORD": "a"}, json.loads(ssh.inputs[-1][1]))

    def test_update_and_uninstall(self):
        """T-301"""
        ssh = FakeSsh()
        self.execute(ssh, "update", yes=True, options=["--allow-older"], terminal=FakeTerminal(interactive=False))
        self.assertIn(("images/bridge.tar", 0, ""), ssh.files)
        self.assertEqual("sudo -n sh /var/tmp/omb-installer.Ab12Cd34/omb-install update --allow-older --yes", ssh.inputs[-1][0])
        self.assertEqual("", ssh.inputs[-1][1])
        ssh = FakeSsh()
        self.execute(ssh, "uninstall", options=["--delete-data"])
        run = ssh.remote("omb-install uninstall")[0]
        self.assertIn("-t", run)
        self.assertTrue(run[-1].endswith("omb-install uninstall --delete-data"))
        self.assertFalse([f for f in ssh.files if f[0].startswith("images")])

    def test_a_host_name_cannot_be_an_option_of_ssh(self):
        with self.assertRaises(InstallError):
            omb_install.Remote(None, "-oProxyCommand=x")


class CommandLineTest(unittest.TestCase):
    """T-282: the command line refuses combinations that cannot work."""

    def test_wrong_combinations(self):
        for argv in (["check", "--user", "a"], ["install", "--yes"], ["install", "--host", "a", "--answers", "b"],
                     ["uninstall", "--yes", "--delete-data"], []):
            with self.subTest(argv), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                omb_install.arguments(argv)


if __name__ == "__main__":
    unittest.main()
