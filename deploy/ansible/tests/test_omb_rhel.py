"""Render tests for the Ansible role tokitaari.omb.omb_rhel (Podman Quadlet units for RHEL 9).

Run: python3 -m unittest discover -s deploy/ansible/tests (needs jinja2 and pyyaml; ansible-lint
is used when installed). See docs/testing/test-catalog.md (T-179).
"""
import os
import re
import shutil
import subprocess
import tempfile
import unittest

import jinja2
import jinja2.nativetypes
import yaml

ROOT = os.path.join(os.path.dirname(__file__), "..")
ROLE = os.path.join(ROOT, "roles", "omb_rhel")
REPO = os.path.join(ROOT, "..", "..")


def pom_version():
    with open(os.path.join(REPO, "pom.xml")) as f:
        return re.search(r"<artifactId>omb</artifactId>\s*<version>([^<]+)</version>", f.read()).group(1)


def defaults():
    with open(os.path.join(ROLE, "defaults", "main.yml")) as f:
        return yaml.safe_load(f)


def render(template, **overrides):
    env = jinja2.Environment(loader=jinja2.FileSystemLoader(os.path.join(ROLE, "templates")),
                             undefined=jinja2.StrictUndefined, keep_trailing_newline=True)
    values = defaults()
    values.update(overrides)
    # Resolve defaults that refer to other variables, as Ansible does.
    for _ in range(3):
        for key, value in list(values.items()):
            if isinstance(value, str) and "{{" in value:
                values[key] = env.from_string(value).render(**values)
    return env.get_template(template).render(**values)


def lines(unit):
    return [line.strip() for line in unit.splitlines()]


class QuadletUnitTest(unittest.TestCase):

    def test_versions_follow_the_project(self):
        with open(os.path.join(ROOT, "galaxy.yml")) as f:
            galaxy = yaml.safe_load(f)
        self.assertEqual(pom_version(), galaxy["version"])
        self.assertEqual(pom_version(), defaults()["omb_version"])

    def test_bridge_unit_is_locked_down(self):
        unit = lines(render("omb.container.j2"))
        for expected in ("ReadOnly=true", "DropCapability=ALL", "NoNewPrivileges=true", "Tmpfs=/tmp",
                         "Volume=/etc/omb:/config:ro,Z", "LogDriver=journald", "Restart=always",
                         "WantedBy=multi-user.target"):
            self.assertIn(expected, unit)
        self.assertIn("Image=ghcr.io/tokitaari/omb:" + pom_version(), unit)
        self.assertIn("Environment=SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/config/application.yml", unit)

    # T-325
    def test_branding_files(self):
        self.assertNotIn("branding", render("omb.container.j2"))
        unit = lines(render("omb.container.j2", omb_branding_files=[{"src": "x", "dest": "branding.yml"}]))
        self.assertIn("Environment=SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/config/application.yml,"
                      "optional:file:/config/branding/branding.yml", unit)
        self.assertIn("Environment=OMB_BRANDING_ASSETSDIR=/config/branding", unit)

    def test_web_port_is_published_and_management_port_only_locally(self):
        unit = lines(render("omb.container.j2"))
        self.assertIn("PublishPort=8080:8080", unit)
        self.assertIn("PublishPort=127.0.0.1:8081:8081", unit)
        unit = lines(render("omb.container.j2", omb_management_address="0.0.0.0"))
        self.assertIn("PublishPort=0.0.0.0:8081:8081", unit)

    def test_health_check_restarts_and_gates_start_and_auto_update(self):
        unit = lines(render("omb.container.j2"))
        # Exec form: the distroless image has no /bin/sh, which the plain-string form needs.
        self.assertIn('HealthCmd=["java","-cp","/app/BOOT-INF/classes","io.github.tokitaari.omb.tools.HealthProbe"]',
                      unit)
        self.assertIn("HealthOnFailure=kill", unit)
        self.assertIn("Notify=healthy", unit)
        self.assertIn("AutoUpdate=registry", unit)
        self.assertNotIn("AutoUpdate=registry", lines(render("omb.container.j2", omb_auto_update=False)))

    def test_passwords_come_from_podman_secrets_never_from_the_unit(self):
        unit = render("omb.container.j2", omb_secrets={"RABBITMQ_PASSWORD": "s3cret", "OMB_SMB_NAS_PASSWORD": "x"})
        self.assertIn("Secret=omb-rabbitmq-password,type=env,target=RABBITMQ_PASSWORD", lines(unit))
        self.assertIn("Secret=omb-omb-smb-nas-password,type=env,target=OMB_SMB_NAS_PASSWORD", lines(unit))
        self.assertNotIn("s3cret", unit)

    def test_external_database(self):
        unit = lines(render("omb.container.j2", omb_database="external",
                            omb_database_url="jdbc:postgresql://db.example:5432/omb", omb_database_user="bridge"))
        self.assertIn("Environment=OMB_DB_URL=jdbc:postgresql://db.example:5432/omb", unit)
        self.assertIn("Environment=OMB_DB_USER=bridge", unit)
        self.assertIn("Secret=omb-db-password,type=env,target=OMB_DB_PASSWORD", unit)
        self.assertFalse([line for line in unit if "omb-postgres" in line])

    def test_database_container_with_volume_health_check_and_shared_password(self):
        bridge = lines(render("omb.container.j2", omb_database="container"))
        self.assertIn("Environment=OMB_DB_URL=jdbc:postgresql://omb-postgres:5432/omb", bridge)
        self.assertIn("Requires=omb-postgres.service", bridge)
        self.assertIn("After=network-online.target omb-postgres.service", bridge)
        self.assertIn("Network=omb.network", bridge)
        db = lines(render("omb-postgres.container.j2", omb_database="container"))
        for expected in ("Network=omb.network", "Volume=omb-postgres.volume:/var/lib/postgresql",
                         "Environment=POSTGRES_DB=omb", "Environment=POSTGRES_USER=omb",
                         "Secret=omb-db-password,type=env,target=POSTGRES_PASSWORD",
                         "HealthCmd=pg_isready -U omb -d omb", "Notify=healthy", "ReadOnly=true",
                         "Restart=always"):
            self.assertIn(expected, db)
        self.assertTrue([line for line in db if re.fullmatch(r"Image=\S+@sha256:[0-9a-f]{64}", line)],
                        "PostgreSQL image pinned by digest")
        self.assertFalse([line for line in db if line.startswith("PublishPort")], "database not published")

    def test_database_backup_runs_daily_and_keeps_a_week(self):
        service = render("omb-postgres-backup.service.j2", omb_database="container")
        self.assertIn("podman exec omb-postgres pg_dump", service)
        self.assertIn("-mtime +7", service)
        timer = lines(render("omb-postgres-backup.timer.j2", omb_database="container"))
        self.assertIn("OnCalendar=*-*-* 02:00:00", timer)
        self.assertIn("Persistent=true", timer)

    @unittest.skipUnless(shutil.which("ansible-lint"), "ansible-lint not installed")
    def test_audit_rules_for_the_setuid_programs_that_podman_installs(self):
        # CIS audit_rules_privileged_commands: Podman pulls in fuse3 with the setuid program
        # /usr/bin/fusermount3 (T-205 on the CIS Level 2 VM).
        self.assertIn("/usr/bin/fusermount3", defaults()["omb_audit_privileged_commands"])
        rules = render("omb-privileged.rules.j2", omb_audit_paths=["/usr/bin/fusermount3"]).splitlines()
        self.assertIn("-a always,exit -F path=/usr/bin/fusermount3 -F perm=x -F auid>=1000 -F auid!=unset "
                      "-F key=privileged", rules)

    def test_audit_rules_only_where_auditd_is_configured(self):
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = {t["name"]: t for t in yaml.safe_load(f)}
        task = tasks["Audit the setuid programs that Podman installs (CIS)"]
        self.assertEqual("/etc/audit/rules.d/omb-privileged.rules", task["ansible.builtin.template"]["dest"])
        self.assertEqual("0600", task["ansible.builtin.template"]["mode"])
        self.assertIn("Load the audit rules", task["notify"])
        self.assertIn("omb_audit_rules_dir.stat.exists", " ".join(task["when"]))
        with open(os.path.join(ROLE, "handlers", "main.yml")) as f:
            handlers = {h["name"]: h for h in yaml.safe_load(f)}
        self.assertEqual("augenrules --load", handlers["Load the audit rules"]["ansible.builtin.command"])

    def test_a_changed_database_unit_restarts_the_database(self):
        # T-302. Before this, a new PostgreSQL image had no effect until the next start of the host.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = {t["name"]: t for t in yaml.safe_load(f)}
        task = tasks["Start the database"]
        # Ansible has the filters selectattr and map from Jinja.
        env = jinja2.nativetypes.NativeEnvironment()
        for changed, expected in (("omb-postgres.container", "restarted"), ("omb.container", "started")):
            results = [{"item": i, "changed": i == changed} for i in ("omb.container", "omb-postgres.container")]
            units = env.from_string(task["vars"]["omb_changed_units"]).render(omb_units={"results": results})
            state = env.from_string(task["ansible.builtin.systemd_service"]["state"]).render(omb_changed_units=units)
            self.assertEqual(expected, state)

    def test_ufw_rules_come_before_the_first_start(self):
        # With an active ufw, the containers have no DNS and no connection to other systems.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = yaml.safe_load(f)
        names = [t["name"] for t in tasks]
        rules = names.index("Let the containers of the bridge through ufw")
        self.assertLess(names.index("Generate the services from the Quadlet units"), names.index("Start the container network"))
        self.assertLess(names.index("Start the container network"), rules)
        self.assertLess(rules, names.index("Start the database"))
        for task in tasks[names.index("Start the container network"):rules + 1]:
            self.assertIn("omb_ufw.stdout", str(task.get("when", task.get("loop"))))
        # Podman sends the packets to the port in the container. A rule for the port of the host has no effect.
        text = str(tasks[rules]["vars"])
        self.assertIn("8080", text)
        self.assertNotIn("omb_http_port", text)

    @unittest.skipUnless(shutil.which("ansible-playbook"), "ansible-playbook is not installed")
    def test_ufw_task_with_and_without_ufw(self):
        # Ansible 2.19 and later evaluates the loop before the condition of the task.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            task = {t["name"]: t for t in yaml.safe_load(f)}["Let the containers of the bridge through ufw"]
        network = {"stdout": '[{"subnets": [{"subnet": "10.89.0.0/24"}]}]'}
        cases = (("no ufw", {}, {"skipped": True}, []),
                 ("inactive", {"stdout": "Status: inactive"}, {"skipped": True}, []),
                 ("active", {"stdout": "Status: active"}, network, [
                     "allow from 10.89.0.0/24 to any port 53 comment Open Message Bridge",
                     "route allow from 10.89.0.0/24 comment Open Message Bridge",
                     "route allow proto tcp to 10.89.0.0/24 port 8080 comment Open Message Bridge"]))
        for name, ufw, omb_network, expected in cases:
            with self.subTest(name), tempfile.TemporaryDirectory() as folder:
                log = os.path.join(folder, "log")
                open(log, "w").close()
                with open(os.path.join(folder, "ufw"), "w") as f:
                    f.write('#!/bin/sh\necho "$*" >> "%s"\n' % log)
                os.chmod(os.path.join(folder, "ufw"), 0o755)
                play = [{"hosts": "localhost", "connection": "local", "gather_facts": False, "tasks": [task], "vars": {
                    "omb_ufw": ufw, "omb_network": omb_network, "omb_firewall": True, "omb_management_address": "127.0.0.1"}}]
                with open(os.path.join(folder, "play.yml"), "w") as f:
                    yaml.safe_dump(play, f)
                result = subprocess.run(["ansible-playbook", "-i", "localhost,", os.path.join(folder, "play.yml")],
                                        env={**os.environ, "PATH": folder + os.pathsep + os.environ["PATH"]},
                                        capture_output=True, text=True)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                with open(log) as f:
                    self.assertEqual(expected, f.read().splitlines())

    def test_ubuntu_packages(self):
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            task = {t["name"]: t for t in yaml.safe_load(f)}["Install Podman 5 with Quadlet (Ubuntu 26.04)"]
        self.assertEqual(["podman", "aardvark-dns"], task["ansible.builtin.apt"]["name"])
        self.assertIn("omb_install_packages", str(task["when"]))

    def test_a_start_after_failed_starts_is_not_refused(self):
        # After five quick failures, systemd refuses the next start for some seconds.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = yaml.safe_load(f)
        names = [t["name"] for t in tasks]
        reset = names.index("Forget the failed starts of an earlier run")
        self.assertEqual("systemctl reset-failed omb.service omb-postgres.service", tasks[reset]["ansible.builtin.command"])
        self.assertIs(False, tasks[reset]["failed_when"])
        self.assertLess(names.index("Generate the services from the Quadlet units"), reset)
        self.assertLess(reset, names.index("Start the database"))

    def test_a_bridge_that_the_role_started_does_not_start_again(self):
        # T-302.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = {t["name"]: t for t in yaml.safe_load(f)}
        self.assertEqual("omb_started", tasks["Start the bridge"]["register"])
        with open(os.path.join(ROLE, "handlers", "main.yml")) as f:
            handlers = {h["name"]: h for h in yaml.safe_load(f)}
        self.assertEqual("omb_started is not changed", handlers["Restart omb"]["when"])

    def test_ansible_lint_production_profile(self):
        result = subprocess.run(["ansible-lint"],
                                cwd=ROOT, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
