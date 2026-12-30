"""Render tests for the Ansible role tokitaari.omb.omb_rhel (Podman Quadlet units for RHEL 9).

Run: python3 -m unittest discover -s deploy/ansible/tests (needs jinja2 and pyyaml; ansible-lint
is used when installed). See docs/testing/test-catalog.md (T-179, T-332 and T-380).
"""
import os
import re
import shlex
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
                             undefined=jinja2.StrictUndefined, trim_blocks=True, keep_trailing_newline=True)
    values = defaults()
    values.update(overrides)
    # Resolve defaults that refer to other variables, as Ansible does.
    for _ in range(3):
        for key, value in list(values.items()):
            if isinstance(value, str) and "{{" in value:
                values[key] = env.from_string(value).render(**values)
    return env.get_template(template).render(**values)


def podman_run(unit):
    """The arguments of "podman run" as systemd gives them to Podman."""
    command = re.search(r"(?ms)^ExecStart=(.*?[^\\])$", unit).group(1).replace("\\\n", " ")
    words = shlex.split(command)
    assert not [w for w in words if re.search(r"(?<!%)%(%%)*[^%]", w.replace("%t/%n", ""))], words
    return [w.replace("%%", "%").replace("$$", "$") for w in words]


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
        self.assertIn("Wants=network-online.target omb-postgres.service", bridge)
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
        for changed, expected in (("omb-postgres.container", "restarted"), ("omb.container", "started"),
                                  ("omb-postgres.service", "restarted"), ("omb.service", "started")):
            kind = changed.split(".")[1]
            results = [{"item": i + "." + kind, "changed": i + "." + kind == changed} for i in ("omb", "omb-postgres")]
            units = env.from_string(task["vars"]["omb_changed_units"]).render(omb_units={"results": results})
            state = env.from_string(task["ansible.builtin.systemd_service"]["state"]).render(omb_changed_units=units)
            self.assertEqual(expected, state)

    def test_ufw_rules_come_before_the_first_start(self):
        # With an active ufw, the containers have no DNS and no connection to other systems.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = yaml.safe_load(f)
        names = [t["name"] for t in tasks]
        rules = names.index("Let the containers of the bridge through ufw")
        self.assertLess(names.index("Load the units"), names.index("Start the container network"))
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
        self.assertLess(names.index("Load the units"), reset)
        self.assertLess(reset, names.index("Start the database"))

    def test_a_bridge_that_the_role_started_does_not_start_again(self):
        # T-302.
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = {t["name"]: t for t in yaml.safe_load(f)}
        self.assertEqual("omb_started", tasks["Start the bridge"]["register"])
        with open(os.path.join(ROLE, "handlers", "main.yml")) as f:
            handlers = {h["name"]: h for h in yaml.safe_load(f)}
        self.assertEqual("omb_started is not changed", handlers["Restart omb"]["when"])

    # T-332
    def test_version_8_has_normal_services(self):
        # Quadlet needs cgroups v2, and Podman 4.9 does not know Notify=healthy.
        unit = render("omb.service.j2", omb_database="container", omb_secrets={"RABBITMQ_PASSWORD": "s3cret"},
                      omb_branding_files=[{"src": "x", "dest": "branding.yml"}])
        self.assertNotIn("s3cret", unit)
        arguments = podman_run(unit)
        for expected in ("--read-only", "--cap-drop=all", "--security-opt=no-new-privileges", "--tmpfs=/tmp",
                         "--volume=/etc/omb:/config:ro,Z", "--log-driver=journald", "--network=omb", "--name=omb",
                         "--publish=8080:8080", "--publish=127.0.0.1:8081:8081", "--health-on-failure=kill",
                         "--label=io.containers.autoupdate=registry", "--env=OMB_BRANDING_ASSETSDIR=/config/branding",
                         "--env=OMB_DB_URL=jdbc:postgresql://omb-postgres:5432/omb",
                         "--secret=omb-db-password,type=env,target=OMB_DB_PASSWORD",
                         "--secret=omb-rabbitmq-password,type=env,target=RABBITMQ_PASSWORD"):
            self.assertIn(expected, arguments)
        self.assertEqual("ghcr.io/tokitaari/omb:" + pom_version(), arguments[-1])
        # The installer reads the image from this line, as in the Quadlet unit.
        self.assertIn("Image=" + arguments[-1], lines(unit))
        for expected in ("Wants=network-online.target omb-postgres.service", "Restart=always", "WantedBy=multi-user.target", "TimeoutStartSec=300"):
            self.assertIn(expected, lines(unit))

    # T-380
    def test_https_is_off_without_a_certificate(self):
        for template in ("omb.container.j2", "omb.service.j2"):
            self.assertNotIn("SSL", render(template))
            self.assertNotIn("omb-web.tls-key", render(template))

    # T-380
    def test_https_with_a_certificate(self):
        unit = render("omb.container.j2", omb_web_certificate="CERT", omb_web_certificate_key="s3cret")
        self.assertNotIn("s3cret", unit)
        for expected in ("Environment=SERVER_SSL_BUNDLE=web", "Environment=SERVER_SSL_ENABLEDPROTOCOLS=TLSv1.3,TLSv1.2",
                         "Environment=SPRING_SSL_BUNDLE_PEM_WEB_KEYSTORE_CERTIFICATE=file:/config/tls/web.crt",
                         "Environment=SPRING_SSL_BUNDLE_PEM_WEB_KEYSTORE_PRIVATEKEY=file:/run/omb-web-tls-key",
                         # Without this line, the management port also uses HTTPS and the health check fails.
                         "Environment=MANAGEMENT_SERVER_SSL_ENABLED=false",
                         # Only the user of the container can read the key.
                         "Secret=omb-web.tls-key,type=mount,uid=65532,gid=65532,mode=0400,target=/run/omb-web-tls-key"):
            self.assertIn(expected, lines(unit))

    # T-380
    def test_the_key_is_only_a_secret(self):
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = {t["name"]: t for t in yaml.safe_load(f)}
        env = jinja2.nativetypes.NativeEnvironment()
        env.filters["dict2items"] = lambda d: [{"key": k, "value": v} for k, v in d.items()]
        store = tasks["Store passwords as Podman secrets"]
        self.assertIs(True, store["no_log"])
        for key, expected in (("", ["DB_PASSWORD"]), ("k", ["DB_PASSWORD", "WEB.TLS_KEY"])):
            items = env.from_string(store["loop"]).render(omb_secrets={}, omb_database_password="x", omb_web_certificate_key=key)
            self.assertEqual(expected, [i["key"] for i in items])
        users = [name for name, task in tasks.items() if "omb_web_certificate_key" in str(task)]
        self.assertEqual(["Check the variables", "Store passwords as Podman secrets"], users)
        self.assertEqual("{{ omb_web_certificate }}", tasks["Write the certificate of the web UI"]["ansible.builtin.copy"]["content"])
        # Without HTTPS, no old certificate or key stays.
        for name in ("Remove the certificate of the web UI when HTTPS is off", "Remove the key of the web UI when HTTPS is off"):
            self.assertTrue(tasks[name]["when"].startswith("omb_web_certificate | length == 0"))
        # Both files cannot have the same name.
        check = env.compile_expression(tasks["Check the variables"]["ansible.builtin.assert"]["that"][-1])
        for certificate, name, expected in (("c", "web.crt", False), ("c", "ca.crt", True), ("", "web.crt", True)):
            self.assertEqual(expected, check(omb_web_certificate=certificate, omb_tls_files=[{"dest": name}]))
        # The role does not delete a file of the user.
        remove = env.compile_expression(tasks["Remove the certificate of the web UI when HTTPS is off"]["when"])
        self.assertTrue(remove(omb_web_certificate="", omb_tls_files=[{"dest": "ca.crt"}]))
        self.assertFalse(remove(omb_web_certificate="", omb_tls_files=[{"dest": "web.crt"}]))

    # T-332
    def test_both_kinds_of_units_have_the_same_settings(self):
        values = {"omb_database": "container", "omb_secrets": {"RABBITMQ_PASSWORD": "x"}, "omb_environment": {"RABBITMQ_HOST": "r"},
                  "omb_branding_files": [{"src": "x", "dest": "branding.yml"}], "omb_web_certificate": "c", "omb_web_certificate_key": "k"}
        options = {"Environment": "env", "Secret": "secret", "PublishPort": "publish", "Volume": "volume", "Tmpfs": "tmpfs",
                   "Network": "network", "HealthInterval": "health-interval", "HealthTimeout": "health-timeout",
                   "HealthRetries": "health-retries", "HealthStartPeriod": "health-start-period", "HealthCmd": "health-cmd",
                   "HealthOnFailure": "health-on-failure", "LogDriver": "log-driver", "ContainerName": "name"}
        for name in ("omb", "omb-postgres"):
            arguments = podman_run(render(name + ".service.j2", **values))
            for line in lines(render(name + ".container.j2", **values)):
                key, _, value = line.partition("=")
                if key in options:
                    value = re.sub(r"^omb\.network$", "omb", value).replace("omb-postgres.volume", "omb-postgres")
                    self.assertIn("--%s=%s" % (options[key], value), arguments, name)

    # T-332
    def test_values_in_a_normal_service_stay_unchanged(self):
        value = 'a b"c\\d$HOME ${x} 100%n \'q\''
        self.assertIn("--env=RABBITMQ_USER=" + value,
                      podman_run(render("omb.service.j2", omb_environment={"RABBITMQ_USER": value})))

    # T-332
    def test_a_normal_service_starts_only_when_the_container_is_healthy(self):
        for name, probe in (("omb", "io.github.tokitaari.omb.tools.HealthProbe"), ("omb-postgres", "pg_isready -U omb -d omb")):
            after, = [line for line in lines(render(name + ".service.j2")) if line.startswith("ExecStartPost=")]
            self.assertIn("until podman exec %s " % name, after)
            self.assertIn(probe, after)
            # A container that stopped ends the wait. "podman healthcheck run" is not in use, because its failures count.
            self.assertIn("podman container exists %s || exit 1" % name, after)

    # T-332
    def test_a_shutdown_stops_the_bridge_before_its_database(self):
        # With the cgroup manager of systemd, a shutdown of the host stops all containers at the same time.
        for name in ("omb", "omb-postgres"):
            self.assertEqual(["/usr/bin/podman", "--cgroup-manager=cgroupfs", "run"], podman_run(render(name + ".service.j2"))[:3])
        self.assertIn("After=network-online.target omb-postgres.service", lines(render("omb.service.j2", omb_database="container")))

    # T-386
    def test_a_failed_first_start_of_the_database_does_not_keep_the_bridge_off(self):
        for template in ("omb.container.j2", "omb.service.j2"):
            unit = lines(render(template, omb_database="container"))
            # With Requires=, systemd cancels the start of the bridge and does not repeat it.
            self.assertFalse([line for line in unit if line.startswith(("Requires=", "BindsTo="))])
            self.assertIn("Wants=network-online.target omb-postgres.service", unit)
            # A stop or a restart of the database still includes the bridge.
            self.assertIn("PartOf=omb-postgres.service", unit)
            self.assertFalse([line for line in lines(render(template, omb_database="external")) if "omb-postgres" in line])
        # Five starts in ten seconds are the limit of systemd. With this delay, it never stops the retries.
        for template in ("omb.container.j2", "omb.service.j2", "omb-postgres.container.j2", "omb-postgres.service.j2"):
            self.assertIn("RestartSec=5", lines(render(template)))

    # T-332
    def test_the_role_selects_the_units(self):
        with open(os.path.join(ROLE, "tasks", "main.yml")) as f:
            tasks = {t["name"]: t for t in yaml.safe_load(f)}
        loop = tasks["Write the units of the services"]["loop"]
        env = jinja2.nativetypes.NativeEnvironment()
        for quadlet, database, expected in (
                (True, "external", ["omb.network", "omb.container"]),
                (True, "container", ["omb.network", "omb.container", "omb-postgres.volume", "omb-postgres.container"]),
                (False, "external", ["omb.service"]), (False, "container", ["omb.service", "omb-postgres.service"])):
            self.assertEqual(expected, env.from_string(loop).render(omb_quadlet=quadlet, omb_database=database))
        # A generated service cannot be enabled, but a normal service must be.
        self.assertIn("not omb_quadlet", str(tasks["Start the services with the host (version 8)"]["when"]))
        self.assertIn("podman-plugins", str(tasks["Install Podman 4.9 (RHEL 8.10)"]))

    def test_ansible_lint_production_profile(self):
        result = subprocess.run(["ansible-lint"],
                                cwd=ROOT, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
