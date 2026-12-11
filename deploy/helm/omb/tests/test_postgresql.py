"""Render tests for the built-in PostgreSQL (CloudNativePG) of the OMB Helm chart.

Run: python3 -m unittest discover -s deploy/helm/omb/tests (needs helm). See docs/testing/test-catalog.md (T-160).
"""
import os
import subprocess
import unittest

import yaml

CHART = os.path.join(os.path.dirname(__file__), "..")
CNPG = "postgresql.cnpg.io/v1/Cluster"
BARMAN = "barmancloud.cnpg.io/v1/ObjectStore"


def render(*sets, api_versions=(CNPG,), expect_failure=False):
    args = ["helm", "template", "omb", CHART]
    for api in api_versions:
        args += ["--api-versions", api]
    for s in sets:
        args += ["--set", s]
    result = subprocess.run(args, capture_output=True, text=True)
    if expect_failure:
        return result
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(result.stdout) if d}


def pod(docs):
    return docs[("Deployment", "omb")]["spec"]["template"]["spec"]


def env(docs):
    return {e["name"]: e for e in pod(docs)["containers"][0]["env"]}


class BuiltInPostgresqlTest(unittest.TestCase):

    def test_off_by_default_uses_the_external_database(self):
        docs = render()
        self.assertFalse([k for k in docs if k[0] in ("Cluster", "ScheduledBackup", "PodMonitor")])
        variables = env(docs)
        self.assertEqual("jdbc:postgresql://postgres:5432/omb", variables["OMB_DB_URL"]["value"])
        self.assertEqual("omb", variables["OMB_DB_USER"]["value"])
        self.assertEqual("omb", variables["OMB_DB_PASSWORD"]["valueFrom"]["secretKeyRef"]["name"])

    def test_enabled_creates_a_cloudnativepg_cluster_with_database_omb(self):
        docs = render("postgresql.enabled=true")
        cluster = docs[("Cluster", "omb-db")]
        self.assertEqual("postgresql.cnpg.io/v1", cluster["apiVersion"])
        spec = cluster["spec"]
        self.assertEqual(1, spec["instances"])
        self.assertEqual({"database": "omb", "owner": "omb"}, spec["bootstrap"]["initdb"])
        self.assertEqual("5Gi", spec["storage"]["size"])
        self.assertNotIn("storageClass", spec["storage"])
        self.assertNotIn("imageName", spec)
        self.assertNotIn("plugins", spec)

    def test_cluster_settings_come_from_values(self):
        spec = render("postgresql.enabled=true", "postgresql.instances=3",
                      "postgresql.imageName=registry.example/postgresql:18.1",
                      "postgresql.storage.size=20Gi", "postgresql.storage.storageClass=fast",
                      "postgresql.resources.requests.memory=1Gi",
                      "postgresql.parameters.max_connections=50")[("Cluster", "omb-db")]["spec"]
        self.assertEqual(3, spec["instances"])
        self.assertEqual("registry.example/postgresql:18.1", spec["imageName"])
        self.assertEqual({"size": "20Gi", "storageClass": "fast"}, spec["storage"])
        self.assertEqual({"requests": {"memory": "1Gi"}}, spec["resources"])
        self.assertEqual({"max_connections": "50"}, spec["postgresql"]["parameters"])

    def test_standbys_confirm_each_commit_so_failover_loses_no_processed_ids(self):
        spec = render("postgresql.enabled=true", "postgresql.instances=3")[("Cluster", "omb-db")]["spec"]
        self.assertEqual({"method": "any", "number": 1, "dataDurability": "required"},
                         spec["postgresql"]["synchronous"])
        spec = render("postgresql.enabled=true", "postgresql.instances=3",
                      "postgresql.synchronous.dataDurability=preferred")[("Cluster", "omb-db")]["spec"]
        self.assertEqual("preferred", spec["postgresql"]["synchronous"]["dataDurability"])
        spec = render("postgresql.enabled=true", "postgresql.instances=3",
                      "postgresql.synchronous.enabled=false")[("Cluster", "omb-db")]["spec"]
        self.assertNotIn("postgresql", spec)
        # A single instance has no standby to wait for.
        self.assertNotIn("postgresql", render("postgresql.enabled=true")[("Cluster", "omb-db")]["spec"])

    def test_bridge_connects_to_the_primary_with_verified_tls_and_the_generated_credentials(self):
        docs = render("postgresql.enabled=true", "database.url=jdbc:postgresql://ignored:5432/x")
        variables = env(docs)
        self.assertEqual(
            "jdbc:postgresql://omb-db-rw:5432/omb?sslmode=verify-full&sslrootcert=/etc/omb/postgresql/ca.crt",
            variables["OMB_DB_URL"]["value"])
        for name, key in (("OMB_DB_USER", "username"), ("OMB_DB_PASSWORD", "password")):
            ref = variables[name]["valueFrom"]["secretKeyRef"]
            self.assertEqual({"name": "omb-db-app", "key": key}, ref)
        spec = pod(docs)
        volume = next(v for v in spec["volumes"] if v["name"] == "postgresql-ca")
        # Only the CA certificate: the secret also holds the CA's private key.
        self.assertEqual({"secretName": "omb-db-ca", "items": [{"key": "ca.crt", "path": "ca.crt"}],
                          "defaultMode": 0o440}, volume["secret"])
        mount = next(m for m in spec["containers"][0]["volumeMounts"] if m["name"] == "postgresql-ca")
        self.assertEqual({"name": "postgresql-ca", "mountPath": "/etc/omb/postgresql", "readOnly": True}, mount)

    def test_created_secret_has_no_database_password_when_built_in(self):
        secret = render("postgresql.enabled=true")[("Secret", "omb")]
        self.assertNotIn("OMB_DB_PASSWORD", secret["stringData"])
        self.assertIn("OMB_DB_PASSWORD", render()[("Secret", "omb")]["stringData"])

    def test_database_is_kept_when_the_release_is_uninstalled(self):
        cluster = render("postgresql.enabled=true")[("Cluster", "omb-db")]
        self.assertEqual("keep", cluster["metadata"]["annotations"]["helm.sh/resource-policy"])
        cluster = render("postgresql.enabled=true", "postgresql.keepOnUninstall=false")[("Cluster", "omb-db")]
        self.assertNotIn("helm.sh/resource-policy", (cluster["metadata"].get("annotations") or {}))

    def test_missing_operator_is_refused_with_install_hint(self):
        result = render("postgresql.enabled=true", api_versions=(), expect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("postgresql.enabled needs the CloudNativePG operator", result.stderr)

    def test_instances_must_be_at_least_one(self):
        result = render("postgresql.enabled=true", "postgresql.instances=0", expect_failure=True)
        self.assertIn("postgresql.instances must be at least 1", result.stderr)

    def test_backups_archive_wal_and_run_on_schedule_with_the_barman_cloud_plugin(self):
        docs = render("postgresql.enabled=true", "postgresql.backup.objectStore=s3-store",
                      api_versions=(CNPG, BARMAN))
        plugins = docs[("Cluster", "omb-db")]["spec"]["plugins"]
        self.assertEqual([{"name": "barman-cloud.cloudnative-pg.io", "isWALArchiver": True,
                           "parameters": {"barmanObjectName": "s3-store", "serverName": "omb-db"}}], plugins)
        backup = docs[("ScheduledBackup", "omb-db")]["spec"]
        self.assertEqual("0 0 2 * * *", backup["schedule"])
        self.assertTrue(backup["immediate"])
        self.assertEqual("self", backup["backupOwnerReference"])
        self.assertEqual({"name": "omb-db"}, backup["cluster"])
        self.assertEqual("plugin", backup["method"])
        self.assertEqual({"name": "barman-cloud.cloudnative-pg.io"}, backup["pluginConfiguration"])

    def test_backups_need_the_barman_cloud_plugin(self):
        result = render("postgresql.enabled=true", "postgresql.backup.objectStore=s3-store",
                        expect_failure=True)
        self.assertIn("postgresql.backup.objectStore needs the Barman Cloud plugin", result.stderr)

    def test_recovery_restores_from_a_backup_and_recreates_database_omb(self):
        docs = render("postgresql.enabled=true", "postgresql.recovery.objectStore=s3-store",
                      "postgresql.recovery.serverName=omb-db", "postgresql.backup.objectStore=s3-store",
                      "postgresql.backup.serverName=omb-db-restored", api_versions=(CNPG, BARMAN))
        spec = docs[("Cluster", "omb-db")]["spec"]
        self.assertEqual({"recovery": {"source": "backup", "database": "omb", "owner": "omb"}}, spec["bootstrap"])
        self.assertEqual([{"name": "backup", "plugin": {"name": "barman-cloud.cloudnative-pg.io", "parameters": {
            "barmanObjectName": "s3-store", "serverName": "omb-db"}}}], spec["externalClusters"])
        # A restored cluster must archive under another name than the one it was restored from.
        self.assertEqual("omb-db-restored", spec["plugins"][0]["parameters"]["serverName"])

    def test_recovery_into_the_archive_it_reads_is_refused(self):
        result = render("postgresql.enabled=true", "postgresql.recovery.objectStore=s3-store",
                        "postgresql.backup.objectStore=s3-store", api_versions=(CNPG, BARMAN),
                        expect_failure=True)
        self.assertIn("postgresql.backup.serverName must differ from postgresql.recovery.serverName",
                      result.stderr)

    def test_pod_monitor_for_database_metrics_is_optional(self):
        self.assertNotIn(("PodMonitor", "omb-db"), render("postgresql.enabled=true"))
        monitor = render("postgresql.enabled=true", "postgresql.podMonitor.enabled=true")[("PodMonitor", "omb-db")]
        self.assertEqual({"matchLabels": {"cnpg.io/cluster": "omb-db", "cnpg.io/podRole": "instance"}},
                         monitor["spec"]["selector"])
        self.assertEqual([{"port": "metrics"}], monitor["spec"]["podMetricsEndpoints"])


if __name__ == "__main__":
    unittest.main()
