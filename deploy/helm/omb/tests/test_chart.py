"""Render tests for the OMB Helm chart. Run: python3 -m unittest discover -s deploy/helm/omb/tests

Requires the helm binary. See docs/testing/test-catalog.md (T-25).
"""
import os
import subprocess
import unittest

import yaml

CHART = os.path.join(os.path.dirname(__file__), "..")


def render(*sets, expect_failure=False):
    args = ["helm", "template", "omb", CHART]
    for s in sets:
        args += ["--set", s]
    result = subprocess.run(args, capture_output=True, text=True)
    if expect_failure:
        return result
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(result.stdout) if d}


def notes(*sets):
    """NOTES.txt as rendered for an install; helm template leaves it out, so a copy renders it as a ConfigMap."""
    import shutil
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        chart = os.path.join(tmp, "omb")
        shutil.copytree(CHART, chart, ignore=shutil.ignore_patterns("tests"))
        shutil.copy(os.path.join(chart, "templates", "NOTES.txt"), os.path.join(chart, "notes.tpl"))
        with open(os.path.join(chart, "templates", "zz-notes.yaml"), "w") as f:
            f.write('apiVersion: v1\nkind: ConfigMap\nmetadata: {name: notes}\ndata:\n  notes: |\n'
                    '{{ tpl (.Files.Get "notes.tpl") . | indent 4 }}\n')
        args = ["helm", "template", "omb", chart]
        for s in sets:
            args += ["--set", s]
        result = subprocess.run(args, capture_output=True, text=True)
        if result.returncode != 0:
            raise AssertionError(result.stderr)
        docs = [d for d in yaml.safe_load_all(result.stdout) if d]
        return next(d for d in docs if d["metadata"]["name"] == "notes")["data"]["notes"]


def deployment(docs):
    return docs[("Deployment", "omb")]


def container(docs):
    return deployment(docs)["spec"]["template"]["spec"]["containers"][0]


class ChartTest(unittest.TestCase):

    def test_lint_passes(self):
        result = subprocess.run(["helm", "lint", CHART, "--strict"], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_image_defaults_to_the_released_image_of_the_chart_version(self):
        # T-143: chart version = appVersion = release version; the image comes from the release workflow.
        with open(os.path.join(CHART, "Chart.yaml")) as f:
            chart = yaml.safe_load(f)
        self.assertEqual(chart["version"], str(chart["appVersion"]))
        self.assertEqual("ghcr.io/tokitaari/omb:" + chart["version"], container(render())["image"])
        self.assertEqual("registry.example/omb:1.2.3",
                         container(render("image.repository=registry.example/omb", "image.tag=1.2.3"))["image"])

    def test_single_instance_with_recreate_strategy_keeps_order(self):
        spec = deployment(render())["spec"]
        self.assertEqual(1, spec["replicas"])
        self.assertEqual("Recreate", spec["strategy"]["type"])

    def test_more_than_one_replica_is_refused(self):
        result = render("replicaCount=2", expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("replicaCount must be 1", result.stderr)

    def test_probes_use_actuator_health_groups_on_management_port(self):
        c = container(render())
        self.assertEqual("/actuator/health/liveness", c["livenessProbe"]["httpGet"]["path"])
        self.assertEqual("/actuator/health/readiness", c["readinessProbe"]["httpGet"]["path"])
        self.assertEqual("management", c["livenessProbe"]["httpGet"]["port"])
        self.assertIn("startupProbe", c)

    def test_routes_are_mounted_from_configmap(self):
        docs = render()
        config = docs[("ConfigMap", "omb")]["data"]["application.yml"]
        self.assertIn("routes:", config)
        c = container(docs)
        env = {e["name"]: e for e in c["env"]}
        self.assertEqual("optional:file:/config/application.yml", env["SPRING_CONFIG_ADDITIONAL_LOCATION"]["value"])
        self.assertIn({"name": "config", "mountPath": "/config", "readOnly": True}, c["volumeMounts"])

    def test_passwords_come_from_existing_secret_not_configmap(self):
        docs = render("secrets.existingSecret=omb-credentials")
        env = {e["name"]: e for e in container(docs)["env"]}
        for name in ["RABBITMQ_PASSWORD", "IBMMQ_PASSWORD", "OMB_DB_PASSWORD"]:
            self.assertEqual({"name": "omb-credentials", "key": name}, env[name]["valueFrom"]["secretKeyRef"])
        self.assertNotIn("password", docs[("ConfigMap", "omb")]["data"]["application.yml"].lower())

    def test_runs_as_non_root_with_read_only_root_filesystem(self):
        docs = render()
        pod = deployment(docs)["spec"]["template"]["spec"]
        c = container(docs)
        self.assertTrue(pod["securityContext"]["runAsNonRoot"])
        self.assertTrue(c["securityContext"]["readOnlyRootFilesystem"])
        self.assertFalse(c["securityContext"]["allowPrivilegeEscalation"])
        self.assertIn({"name": "tmp", "mountPath": "/tmp"}, c["volumeMounts"])

    def test_metrics_are_scrapeable(self):
        docs = render()
        service = docs[("Service", "omb")]
        self.assertEqual("/actuator/prometheus", service["metadata"]["annotations"]["prometheus.io/path"])
        self.assertEqual("8081", service["metadata"]["annotations"]["prometheus.io/port"])
        self.assertNotIn(("ServiceMonitor", "omb"), docs)
        self.assertIn(("ServiceMonitor", "omb"), render("metrics.serviceMonitor.enabled=true"))

    def test_dead_letter_alert_is_optional_and_fires_on_any_new_dead_letter(self):
        self.assertNotIn(("PrometheusRule", "omb"), render())
        rule_doc = render("metrics.prometheusRule.enabled=true")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        alert = rules["OmbDeadLetters"]
        self.assertIn("increase(omb_dead_letters_total", alert["expr"])
        self.assertIn("> 0", alert["expr"])
        self.assertEqual("warning", alert["labels"]["severity"])
        self.assertIn("{{ $labels.route }}", alert["annotations"]["summary"])

    def test_web_ui_local_users_come_from_a_secret_file(self):
        c = container(render())
        env = {e["name"]: e for e in c["env"]}
        self.assertEqual("optional:file:/config/application.yml", env["SPRING_CONFIG_ADDITIONAL_LOCATION"]["value"])

        docs = render("ui.usersSecret=omb-ui-users")
        c = container(docs)
        env = {e["name"]: e for e in c["env"]}
        self.assertEqual("optional:file:/config/application.yml,optional:file:/config-users/users.yml",
                         env["SPRING_CONFIG_ADDITIONAL_LOCATION"]["value"])
        self.assertIn({"name": "ui-users", "mountPath": "/config-users", "readOnly": True}, c["volumeMounts"])
        volumes = {v["name"]: v for v in deployment(docs)["spec"]["template"]["spec"]["volumes"]}
        self.assertEqual("omb-ui-users", volumes["ui-users"]["secret"]["secretName"])

    def test_web_ui_oidc_settings_with_client_secret_from_secret(self):
        self.assertNotIn("SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_SSO_CLIENT_ID",
                         {e["name"] for e in container(render())["env"]})
        docs = render("ui.oidc.enabled=true", "ui.oidc.issuerUri=https://idp.example/realms/x",
                      "ui.oidc.clientId=omb", "ui.oidc.rolesClaim=realm_access.roles",
                      "secrets.existingSecret=omb-credentials")
        env = {e["name"]: e for e in container(docs)["env"]}
        self.assertEqual("omb", env["SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_SSO_CLIENT_ID"]["value"])
        self.assertEqual("https://idp.example/realms/x",
                         env["SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_SSO_ISSUER_URI"]["value"])
        self.assertEqual({"name": "omb-credentials", "key": "OIDC_CLIENT_SECRET"},
                         env["SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_SSO_CLIENT_SECRET"]["valueFrom"]["secretKeyRef"])
        self.assertEqual("realm_access.roles", env["OMB_UI_OIDC_ROLES_CLAIM"]["value"])
        self.assertEqual("openid,profile", env["SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_SSO_SCOPE"]["value"])

    def test_api_bearer_tokens_and_basic_auth_switch(self):
        """T-132"""
        env = {e["name"]: e.get("value") for e in container(render())["env"]}
        self.assertEqual("true", env["OMB_API_BASIC_AUTH"])
        self.assertNotIn("SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI", env)

        docs = render("api.basicAuth=false", "api.jwt.issuerUri=https://login.example/tenant/v2.0",
                      "api.jwt.audiences={api://omb,omb-api}")
        env = {e["name"]: e.get("value") for e in container(docs)["env"]}
        self.assertEqual("false", env["OMB_API_BASIC_AUTH"])
        self.assertEqual("https://login.example/tenant/v2.0", env["SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI"])
        self.assertEqual("api://omb", env["SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_AUDIENCES_0_"])
        self.assertEqual("omb-api", env["SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_AUDIENCES_1_"])

        result = render("api.jwt.issuerUri=https://login.example/tenant/v2.0", expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("api.jwt.audiences is required with api.jwt.issuerUri", result.stderr)
    def test_web_ui_oidc_reads_several_claims_and_groups_per_role(self):
        """T-127"""
        base = ["ui.oidc.enabled=true", "ui.oidc.issuerUri=https://idp.example/realms/x", "ui.oidc.clientId=omb"]
        env = {e["name"]: e.get("value") for e in container(render(*base))["env"]}
        # Without settings the bridge's defaults apply (roles claim, omb-viewer/-operator/-admin).
        self.assertEqual("roles", env["OMB_UI_OIDC_ROLES_CLAIM"])
        self.assertEqual("", env["OMB_UI_OIDC_ADMIN_ROLE"])
        self.assertFalse([n for n in env if n.startswith("OMB_UI_OIDC_") and n.endswith("_0_")])

        docs = render(*base, "ui.oidc.rolesClaims={roles,groups}",
                      "ui.oidc.adminRoles[0]=CN=OMB-Admins\\,OU=Groups\\,DC=corp",
                      "ui.oidc.adminRoles[1]=4f2a-admins", "ui.oidc.operatorRoles={/IT/omb-operators}",
                      "ui.oidc.viewerRoles={omb-viewers}")
        env = {e["name"]: e.get("value") for e in container(docs)["env"]}
        # Indexed variables, so a value with commas (a distinguished name) stays one value.
        self.assertEqual("roles", env["OMB_UI_OIDC_ROLESCLAIMS_0_"])
        self.assertEqual("groups", env["OMB_UI_OIDC_ROLESCLAIMS_1_"])
        self.assertEqual("CN=OMB-Admins,OU=Groups,DC=corp", env["OMB_UI_OIDC_ADMINROLES_0_"])
        self.assertEqual("4f2a-admins", env["OMB_UI_OIDC_ADMINROLES_1_"])
        self.assertEqual("/IT/omb-operators", env["OMB_UI_OIDC_OPERATORROLES_0_"])
        self.assertEqual("omb-viewers", env["OMB_UI_OIDC_VIEWERROLES_0_"])

    def test_web_ui_oidc_requires_issuer_and_client(self):
        result = render("ui.oidc.enabled=true", expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("ui.oidc.issuerUri and ui.oidc.clientId are required", result.stderr)

    def test_configuration_source_defaults_to_files(self):
        env = {e["name"]: e.get("value") for e in container(render())["env"]}
        self.assertEqual("file", env["OMB_CONFIG_SOURCE"])
        self.assertNotIn("OMB_CONFIG_SEEDFILE", env)

    def test_database_source_seeds_version_1_from_the_mounted_configuration(self):
        env = {e["name"]: e.get("value") for e in container(render("configSource=database"))["env"]}
        self.assertEqual("database", env["OMB_CONFIG_SOURCE"])
        self.assertEqual("file:/config/application.yml", env["OMB_CONFIG_SEEDFILE"])

    def test_unknown_configuration_source_is_refused(self):
        result = render("configSource=git", expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("configSource", result.stderr)

    def test_created_secret_holds_the_oidc_client_secret(self):
        docs = render("ui.oidc.enabled=true", "ui.oidc.issuerUri=https://idp", "ui.oidc.clientId=omb",
                      "secrets.oidcClientSecret=s3cret")
        self.assertEqual("s3cret", docs[("Secret", "omb")]["stringData"]["OIDC_CLIENT_SECRET"])

    def test_azure_workload_identity_uses_the_given_service_account_and_pod_label(self):
        spec = deployment(render())["spec"]["template"]
        self.assertNotIn("serviceAccountName", spec["spec"])

        docs = render("serviceAccountName=omb-bridge", "podLabels.azure\\.workload\\.identity/use=true")
        template = deployment(docs)["spec"]["template"]
        self.assertEqual("omb-bridge", template["spec"]["serviceAccountName"])
        self.assertEqual("true", str(template["metadata"]["labels"]["azure.workload.identity/use"]).lower())
        # Selector labels stay unchanged, so existing Deployments can be upgraded.
        self.assertNotIn("azure.workload.identity/use", deployment(docs)["spec"]["selector"]["matchLabels"])

    # ---- TLS (T-92) ----------------------------------------------------------------------

    def test_tls_secrets_are_mounted_read_only_for_the_pod_group(self):
        docs = render()
        self.assertFalse([v for v in deployment(docs)["spec"]["template"]["spec"]["volumes"] if v["name"].startswith("tls-")])

        docs = render("tls.secrets[0].secretName=partner-tls", "tls.secrets[0].mountPath=/etc/omb/tls/partner",
                      "tls.secrets[1].secretName=central-tls", "tls.secrets[1].mountPath=/etc/omb/tls/central")
        c = container(docs)
        self.assertIn({"name": "tls-0", "mountPath": "/etc/omb/tls/partner", "readOnly": True}, c["volumeMounts"])
        self.assertIn({"name": "tls-1", "mountPath": "/etc/omb/tls/central", "readOnly": True}, c["volumeMounts"])
        volumes = {v["name"]: v for v in deployment(docs)["spec"]["template"]["spec"]["volumes"]}
        self.assertEqual("partner-tls", volumes["tls-0"]["secret"]["secretName"])
        self.assertEqual(0o440, volumes["tls-0"]["secret"]["defaultMode"])
        self.assertEqual("central-tls", volumes["tls-1"]["secret"]["secretName"])

    def test_tls_secret_entries_need_name_and_path(self):
        result = render("tls.secrets[0].secretName=partner-tls", expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("each entry of tls.secrets needs secretName and mountPath", result.stderr)

    def test_tls_of_the_default_connections_becomes_spring_settings(self):
        env = {e["name"]: e.get("value") for e in container(render())["env"]}
        self.assertFalse([n for n in env if "_TLS_" in n])

        docs = render("rabbitmq.port=5671", "rabbitmq.tls.ca=/etc/omb/tls/rabbitmq/ca.crt",
                      "rabbitmq.tls.privateKey=/etc/omb/tls/rabbitmq/tls.key",
                      "rabbitmq.tls.certificate=/etc/omb/tls/rabbitmq/tls.crt", "rabbitmq.tls.verifyHostname=false",
                      "ibmmq.tls.ca=/etc/omb/tls/ibmmq/ca.crt", "ibmmq.tls.cipherSuite=TLS_AES_256_GCM_SHA384",
                      "ibmmq.tls.peerName=CN=qm1")
        env = {e["name"]: e.get("value") for e in container(docs)["env"]}
        # Spring binds OMB_RABBITMQ_TLS_PRIVATEKEY to omb.rabbitmq.tls.private-key.
        self.assertEqual("5671", env["RABBITMQ_PORT"])
        self.assertEqual("/etc/omb/tls/rabbitmq/ca.crt", env["OMB_RABBITMQ_TLS_CA"])
        self.assertEqual("/etc/omb/tls/rabbitmq/tls.key", env["OMB_RABBITMQ_TLS_PRIVATEKEY"])
        self.assertEqual("/etc/omb/tls/rabbitmq/tls.crt", env["OMB_RABBITMQ_TLS_CERTIFICATE"])
        self.assertEqual("false", env["OMB_RABBITMQ_TLS_VERIFYHOSTNAME"])
        self.assertEqual("/etc/omb/tls/ibmmq/ca.crt", env["OMB_IBMMQ_TLS_CA"])
        self.assertEqual("TLS_AES_256_GCM_SHA384", env["OMB_IBMMQ_TLS_CIPHERSUITE"])
        self.assertEqual("CN=qm1", env["OMB_IBMMQ_TLS_PEERNAME"])

    def test_default_rabbitmq_and_ibmmq_connections_can_be_switched_off(self):
        """T-138"""
        env = {e["name"]: e for e in container(render())["env"]}
        self.assertEqual("true", env["OMB_RABBITMQ_ENABLED"]["value"])
        self.assertEqual("true", env["OMB_IBMMQ_ENABLED"]["value"])
        self.assertIn("RABBITMQ_HOST", env)
        self.assertIn("IBMMQ_QMGR", env)
        self.assertIn("RABBITMQ_PASSWORD", env)

        env = {e["name"]: e for e in container(render(
            "rabbitmq.enabled=false", "ibmmq.enabled=false",
            "rabbitmq.tls.ca=/etc/omb/tls/rabbitmq/ca.crt", "ibmmq.tls.ca=/etc/omb/tls/ibmmq/ca.crt"))["env"]}
        self.assertEqual("false", env["OMB_RABBITMQ_ENABLED"]["value"])
        self.assertEqual("false", env["OMB_IBMMQ_ENABLED"]["value"])
        for name in ["RABBITMQ_HOST", "RABBITMQ_PORT", "RABBITMQ_USER", "RABBITMQ_PASSWORD", "OMB_RABBITMQ_TLS_CA",
                     "IBMMQ_QMGR", "IBMMQ_CHANNEL", "IBMMQ_CONN_NAME", "IBMMQ_USER", "IBMMQ_PASSWORD",
                     "OMB_IBMMQ_TLS_CA"]:
            self.assertNotIn(name, env)
        self.assertIn("OMB_DB_PASSWORD", env)

    def test_rabbitmq_heartbeat_reaches_all_rabbitmq_connections(self):
        """T-244"""
        env = {e["name"]: e.get("value") for e in container(render())["env"]}
        self.assertEqual("15s", env["OMB_RABBITMQ_HEARTBEAT"])
        env = {e["name"]: e.get("value") for e in container(render("rabbitmq.heartbeat=30s"))["env"]}
        self.assertEqual("30s", env["OMB_RABBITMQ_HEARTBEAT"])
        # Named connections use the heartbeat too, also without the default connection.
        env = {e["name"]: e.get("value") for e in container(render("rabbitmq.enabled=false"))["env"]}
        self.assertEqual("15s", env["OMB_RABBITMQ_HEARTBEAT"])

    def test_smb_clock_alert_fires_for_a_difference_over_the_configured_seconds(self):
        # T-252: a file server clock that differs from the bridge clock gives an alert.
        rule_doc = render("metrics.prometheusRule.enabled=true")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        alert = rules["OmbSmbClockOffset"]
        self.assertIn("abs(omb_smb_clock_offset_seconds)", alert["expr"])
        self.assertTrue(alert["expr"].endswith("> 60"), alert["expr"])
        self.assertIn("{{ $labels.connection }}", alert["annotations"]["summary"])
        rule_doc = render("metrics.prometheusRule.enabled=true",
                          "metrics.prometheusRule.smbClockOffsetSeconds=5")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        self.assertTrue(rules["OmbSmbClockOffset"]["expr"].endswith("> 5"))

    def test_history_alert_fires_when_the_bridge_could_not_write_a_record(self):
        # T-370
        rule_doc = render("metrics.prometheusRule.enabled=true")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        alert = rules["OmbMessageHistoryGap"]
        self.assertEqual("increase(omb_message_history_failed_total[15m]) > 0", alert["expr"])
        self.assertEqual("warning", alert["labels"]["severity"])

    def test_labels_of_the_alert_rules(self):
        # T-371: with labels, the chart gave an error, because a rule was inside the label block.
        rule_doc = render("metrics.prometheusRule.enabled=true",
                          "metrics.prometheusRule.labels.release=prometheus")[("PrometheusRule", "omb")]
        self.assertEqual("prometheus", rule_doc["metadata"]["labels"]["release"])
        without = render("metrics.prometheusRule.enabled=true")[("PrometheusRule", "omb")]
        self.assertEqual(without["spec"], rule_doc["spec"])

    def test_message_history_settings(self):
        # T-370: without values, the defaults of the bridge and the settings in "config" apply.
        names = [e["name"] for e in container(render())["env"]]
        self.assertFalse([n for n in names if n.startswith("OMB_MESSAGEHISTORY")])
        env = {e["name"]: e.get("value") for e in container(render(
            "messageHistory.enabled=false", "messageHistory.retention=365d"))["env"]}
        self.assertEqual(("false", "365d"), (env["OMB_MESSAGEHISTORY_ENABLED"], env["OMB_MESSAGEHISTORY_RETENTION"]))

    def test_certificate_expiry_alert_fires_before_the_configured_days(self):
        rule_doc = render("metrics.prometheusRule.enabled=true")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        alert = rules["OmbTlsCertificateExpiresSoon"]
        self.assertIn("omb_tls_certificate_expiry_seconds", alert["expr"])
        self.assertTrue(alert["expr"].endswith("< 1209600"), alert["expr"])
        self.assertIn("{{ $labels.connection }}", alert["annotations"]["summary"])
        rule_doc = render("metrics.prometheusRule.enabled=true",
                          "metrics.prometheusRule.certificateExpiryDays=30")[("PrometheusRule", "omb")]
        rules = {r["alert"]: r for g in rule_doc["spec"]["groups"] for r in g["rules"]}
        self.assertTrue(rules["OmbTlsCertificateExpiresSoon"]["expr"].endswith("< 2592000"))


    # T-118 Customer branding of the web UI
    def test_branding_settings_become_omb_branding_and_files_come_from_a_configmap(self):
        docs = render()
        self.assertNotIn("branding.yml", docs[("ConfigMap", "omb")]["data"])
        self.assertNotIn("branding", [v["name"] for v in deployment(docs)["spec"]["template"]["spec"]["volumes"]])

        docs = render("branding.settings.title=ACME Message Hub", "branding.settings.colors.primary=#c8102e",
                      "branding.settings.environment.label=PROD", "branding.existingConfigMap=omb-branding")
        config = yaml.safe_load(docs[("ConfigMap", "omb")]["data"]["branding.yml"])
        self.assertEqual({"title": "ACME Message Hub", "colors": {"primary": "#c8102e"},
                          "environment": {"label": "PROD"}, "assets-dir": "/branding"}, config["omb"]["branding"])
        env = {e["name"]: e.get("value") for e in container(docs)["env"]}
        # T-325 The ConfigMap can have a file branding.yml. The settings of the chart come later, thus they have priority.
        self.assertEqual(["application.yml", "/branding/branding.yml", "/config/branding.yml"],
                         [p.replace("optional:file:", "").replace("/config/app", "app")
                          for p in env["SPRING_CONFIG_ADDITIONAL_LOCATION"].split(",")])
        volumes = {v["name"]: v for v in deployment(docs)["spec"]["template"]["spec"]["volumes"]}
        self.assertEqual("omb-branding", volumes["branding"]["configMap"]["name"])
        mounts = {m["name"]: m for m in container(docs)["volumeMounts"]}
        self.assertEqual("/branding", mounts["branding"]["mountPath"])
        self.assertTrue(mounts["branding"]["readOnly"])

    # T-329 One ConfigMap per file: the limit of 1 MiB is then for each file.
    def test_branding_files_come_from_more_than_one_configmap(self):
        for first in ([], ["omb-branding"]):
            with self.subTest(first):
                docs = render("branding.existingConfigMaps={omb-logo,omb-font}",
                              *["branding.existingConfigMap=" + name for name in first])
                volumes = {v["name"]: v for v in deployment(docs)["spec"]["template"]["spec"]["volumes"]}
                self.assertEqual([{"configMap": {"name": name}} for name in first + ["omb-logo", "omb-font"]],
                                 volumes["branding"]["projected"]["sources"])
                self.assertIn("/branding", [m["mountPath"] for m in container(docs)["volumeMounts"]])
                config = yaml.safe_load(docs[("ConfigMap", "omb")]["data"]["branding.yml"])
                self.assertEqual("/branding", config["omb"]["branding"]["assets-dir"])
                env = {e["name"]: e.get("value") for e in container(docs)["env"]}
                self.assertIn("/branding/branding.yml", env["SPRING_CONFIG_ADDITIONAL_LOCATION"])

    def test_web_ui_and_management_use_separate_ports(self):
        """T-163: the ingress gets port http only; probes and metrics stay on port management."""
        docs = render()
        c = container(docs)
        ports = {p["name"]: p["containerPort"] for p in c["ports"]}
        self.assertEqual({"http": 8080, "management": 8081}, ports)
        service = {p["name"]: p for p in docs[("Service", "omb")]["spec"]["ports"]}
        self.assertEqual((8080, "http"), (service["http"]["port"], service["http"]["targetPort"]))
        self.assertEqual((8081, "management"), (service["management"]["port"], service["management"]["targetPort"]))
        for probe in ["startupProbe", "livenessProbe", "readinessProbe"]:
            self.assertEqual("management", c[probe]["httpGet"]["port"])
        monitor = render("metrics.serviceMonitor.enabled=true")[("ServiceMonitor", "omb")]
        self.assertEqual("management", monitor["spec"]["endpoints"][0]["port"])

    def test_login_and_session_settings(self):
        """T-163: session timeout, login throttling and hidden dead-letter content are chart values."""
        env = {e["name"]: e.get("value") for e in container(render())["env"]}
        self.assertEqual("30m", env["OMB_SESSION_TIMEOUT"])
        self.assertEqual("false", env["OMB_UI_HIDEDEADLETTERCONTENT"])
        self.assertEqual("5", env["OMB_UI_LOGIN_MAXFAILURES"])
        self.assertEqual("20", env["OMB_UI_LOGIN_MAXADDRESSFAILURES"])
        self.assertEqual("15m", env["OMB_UI_LOGIN_LOCKDURATION"])
        env = {e["name"]: e.get("value") for e in container(render(
            "ui.sessionTimeout=8h", "ui.hideDeadLetterContent=true", "ui.login.maxFailures=3"))["env"]}
        self.assertEqual(("8h", "true", "3"), (env["OMB_SESSION_TIMEOUT"], env["OMB_UI_HIDEDEADLETTERCONTENT"],
                                               env["OMB_UI_LOGIN_MAXFAILURES"]))

    def test_pod_does_not_mount_a_service_account_token_by_default(self):
        """T-165: the bridge never calls the Kubernetes API."""
        pod = deployment(render())["spec"]["template"]["spec"]
        self.assertFalse(pod["automountServiceAccountToken"])
        pod = deployment(render("automountServiceAccountToken=true"))["spec"]["template"]["spec"]
        self.assertTrue(pod["automountServiceAccountToken"])

    def test_network_policy_is_optional_and_limits_traffic(self):
        """T-166: ingress only to the two ports from the given peers; egress only to DNS and the given ports."""
        self.assertNotIn(("NetworkPolicy", "omb"), render())
        policy = render("networkPolicy.enabled=true",
                        "networkPolicy.ingressFrom[0].namespaceSelector.matchLabels.name=ingress-nginx",
                        "networkPolicy.metricsFrom[0].namespaceSelector.matchLabels.name=monitoring",
                        "networkPolicy.egressPorts={5432,5671,1414,445,443}")[("NetworkPolicy", "omb")]
        spec = policy["spec"]
        self.assertEqual(["Ingress", "Egress"], spec["policyTypes"])
        self.assertEqual({"app.kubernetes.io/name": "omb", "app.kubernetes.io/instance": "omb"},
                         spec["podSelector"]["matchLabels"])
        http, management = spec["ingress"]
        self.assertEqual([{"port": "http", "protocol": "TCP"}], http["ports"])
        self.assertEqual([{"namespaceSelector": {"matchLabels": {"name": "ingress-nginx"}}}], http["from"])
        self.assertEqual([{"port": "management", "protocol": "TCP"}], management["ports"])
        self.assertEqual([{"namespaceSelector": {"matchLabels": {"name": "monitoring"}}}], management["from"])
        dns, others = spec["egress"]
        self.assertEqual([{"port": 53, "protocol": "UDP"}, {"port": 53, "protocol": "TCP"}], dns["ports"])
        self.assertEqual([5432, 5671, 1414, 445, 443], [p["port"] for p in others["ports"]])

    def test_notes_warn_when_the_chart_creates_the_secret_from_values(self):
        """T-167: passwords in values files end up in Git and in the Helm release history."""
        self.assertIn("WARNING: the chart created Secret omb from passwords in the values",
                      notes("secrets.rabbitmqPassword=x"))
        self.assertNotIn("WARNING", notes("secrets.existingSecret=omb-credentials"))

    def test_optional_migration_user_owns_the_tables(self):
        """T-169: with database.migrationUsername the tables belong to that user, its password from the Secret."""
        env = {e["name"]: e for e in container(render())["env"]}
        self.assertNotIn("OMB_DB_MIGRATION_USER", env)
        self.assertNotIn("OMB_DB_MIGRATION_PASSWORD", env)
        env = {e["name"]: e for e in container(render("database.migrationUsername=omb_owner",
                                                      "secrets.existingSecret=omb-credentials"))["env"]}
        self.assertEqual("omb_owner", env["OMB_DB_MIGRATION_USER"]["value"])
        self.assertEqual({"name": "omb-credentials", "key": "OMB_DB_MIGRATION_PASSWORD"},
                         env["OMB_DB_MIGRATION_PASSWORD"]["valueFrom"]["secretKeyRef"])
        secret = render("database.migrationUsername=omb_owner", "secrets.databaseMigrationPassword=p")[("Secret", "omb")]
        self.assertEqual("p", secret["stringData"]["OMB_DB_MIGRATION_PASSWORD"])


if __name__ == "__main__":
    unittest.main()
