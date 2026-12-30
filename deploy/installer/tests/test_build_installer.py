"""Test of dev/build-installer.py (T-292 in docs/testing/test-catalog.md).

It replaces the downloads with small local files.
Run with: python3 -m unittest discover -s deploy/installer/tests
"""
import importlib.util
import json
import os
import re
import sys
import tarfile
import tempfile
import unittest
from unittest import mock
import zipfile

sys.dont_write_bytecode = True
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
sys.path.insert(0, os.path.join(REPO, "deploy", "installer"))
import omb_install  # noqa: E402

spec = importlib.util.spec_from_file_location("build_installer", os.path.join(REPO, "dev", "build-installer.py"))
build_installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build_installer)

DIGEST = "sha256:" + "b" * 64


class BuildInstallerTest(unittest.TestCase):

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = folder.name
        self.cache = os.path.join(self.folder, "cache")
        for path, version, package, _ in build_installer.COLLECTIONS:
            wheel = os.path.join(self.cache, package.replace("==", "-"), "ansible.whl")
            os.makedirs(os.path.dirname(wheel))
            with zipfile.ZipFile(wheel, "w") as z:
                prefix = "ansible_collections/%s/" % path
                z.writestr(prefix + "MANIFEST.json", json.dumps({"collection_info": {"version": version}}))
                z.writestr(prefix + "COPYING", "GPL")
                z.writestr(prefix + "tests/unit.py", "")
        self.addCleanup(setattr, build_installer, "copy_image", build_installer.copy_image)
        build_installer.copy_image = self.copy_image
        self.copied = []

    def copy_image(self, source, image, arch, file, tls_verify):
        self.copied.append((source, image["digest"], arch))
        with open(file, "w") as f:
            f.write(image["name"] + arch)

    def build(self, name="out"):
        return build_installer.build(os.path.join(self.folder, name), DIGEST, ["amd64", "arm64"], self.cache,
                                     "registry/omb", "mirror/postgres")

    def test_the_download_works_with_python_3_9(self):
        # The package ansible 9 needs Python 3.10 to run. The build only unpacks files from it.
        with mock.patch.object(build_installer.subprocess, "run", side_effect=InterruptedError) as run:
            with self.assertRaises(InterruptedError):
                build_installer.fetch_collections(self.folder, os.path.join(self.folder, "empty-cache"))
        self.assertIn("--ignore-requires-python", run.call_args.args[0])

    def test_the_archives(self):
        archives = self.build()
        version = build_installer.version()
        self.assertEqual(["omb-installer-%s%s.tar.gz" % (version, s) for s in ("", "-offline-amd64", "-offline-arm64")],
                         [os.path.basename(a) for a in archives])
        for archive, offline in zip(archives, (None, "amd64", "arm64")):
            with tarfile.open(archive) as tar:
                root = "omb-installer-" + version
                files = {m.name[len(root) + 1:]: m for m in tar}
                release = json.load(tar.extractfile(root + "/release.json"))
            self.assertEqual((version, offline), (release["version"], release.get("offline")))
            self.assertEqual(DIGEST, release["images"]["bridge"]["digest"])
            self.assertEqual(offline is not None, "images/bridge.tar" in files)
            self.assertEqual(omb_install.SHIPPED - (set() if offline else {"images"}), {f.split("/")[0] for f in files if f})
            self.assertEqual(0o755, files["omb-install"].mode)
            self.assertIn("branding-example/logo.svg", files)
            self.assertIn("ansible_collections/tokitaari/omb/roles/omb_rhel/tasks/main.yml", files)
            self.assertIn("ansible_collections/containers/podman/COPYING", files)
            self.assertNotIn("ansible_collections/containers/podman/tests/unit.py", files)
            self.assertFalse([f for f in files if "__pycache__" in f or "omb_kubernetes" in f])
        self.assertIn(("registry/omb", DIGEST, "arm64"), self.copied)

    def test_the_branding_example_is_ready_for_the_installer(self):
        folder = os.path.join(self.folder, "example")
        build_installer.copy_branding_example(folder)
        self.assertEqual(set(os.listdir(folder)), set(omb_install.read_branding(folder)))
        with open(os.path.join(folder, "branding.yml"), encoding="utf-8") as f:
            self.assertNotIn("assets-dir", f.read())

    def test_the_same_input_gives_the_same_archive(self):
        self.assertEqual([build_installer.sha256(a) for a in self.build("a")],
                         [build_installer.sha256(a) for a in self.build("b")])

    def test_the_postgresql_image_is_the_image_of_the_role(self):
        name, tag, digest = build_installer.postgres_image()
        self.assertEqual("docker.io/library/postgres", name)
        self.assertTrue(re.fullmatch(r"[0-9.]+", tag) and digest.startswith("sha256:"))

    def test_a_wrong_digest_stops(self):
        with self.assertRaises(SystemExit):
            build_installer.build(self.folder, "latest", [], self.cache, "a", "b")


if __name__ == "__main__":
    unittest.main()
