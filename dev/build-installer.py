#!/usr/bin/env python3
"""Builds the archives of the installer omb-install (deploy/installer) for a release.

The standard archive has the installer, the Ansible collections, the Helm chart and the image digests. An offline
archive also has the images of one processor type. The release workflow runs this script after it
pushed the image. See docs/releasing.md.

Usage: dev/build-installer.py --digest sha256:<digest of the pushed image> --out dist [--offline amd64 --offline arm64]
Needs: Python 3.9 or later and pip. For --offline also skopeo.
"""
import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
SOURCE = os.path.join(REPO, "deploy", "installer")
CHART = os.path.join(REPO, "deploy", "helm", "omb")
BRIDGE = "ghcr.io/tokitaari/omb"
# The collections that the role needs, from the package "ansible" on PyPI. RHEL 9 has ansible-core 2.14.
# These are the newest versions that the package has for ansible-core 2.14. pip checks the SHA-256. The
# build only unpacks the wheels, thus the Python version that the package needs has no effect.
COLLECTIONS = [
    ("containers/podman", "1.16.2", "ansible==9.13.0", "b64c6e8cad0171576e0ed4b1fd48a5dc551128580dbb979d0e8b4cd85b969074"),
    ("ansible/posix", "1.5.4", "ansible==8.7.0", "fa7d3bc2dfdb0ab031df645814ff86b15cb5ec041bfbee4041f795abfa5646ca"),
]
SKIPPED = ("tests/", "changelogs/", ".github/", "docs/", "ci/", "hacking/", ".azure-pipelines/")


def version():
    with open(os.path.join(REPO, "pom.xml")) as f:
        return re.search(r"<artifactId>omb</artifactId>\s*<version>([^<]+)</version>", f.read()).group(1)


def postgres_image():
    """(name, tag, digest) of the PostgreSQL image in the defaults of the role."""
    with open(os.path.join(REPO, "deploy", "ansible", "roles", "omb_rhel", "defaults", "main.yml")) as f:
        return re.search(r"^omb_postgres_image: (\S+):([^:@\s]+)@(sha256:[0-9a-f]{64})$", f.read(), re.M).groups()


def fetch_collections(target, cache):
    """Takes the two collections from the wheels of the package ansible."""
    for path, wanted, package, digest in COLLECTIONS:
        folder = os.path.join(cache, package.replace("==", "-"))
        if not (os.path.isdir(folder) and any(n.endswith(".whl") for n in os.listdir(folder))):
            os.makedirs(folder, exist_ok=True)
            requirements = os.path.join(folder, "requirements.txt")
            with open(requirements, "w") as f:
                f.write("%s --hash=sha256:%s\n" % (package, digest))
            subprocess.run([sys.executable, "-m", "pip", "download", "-q", "--no-deps", "--only-binary=:all:",
                            "--ignore-requires-python", "--require-hashes", "-d", folder, "-r", requirements], check=True)
        wheel = next(os.path.join(folder, n) for n in os.listdir(folder) if n.endswith(".whl"))
        prefix = "ansible_collections/%s/" % path
        with zipfile.ZipFile(wheel) as z:
            manifest = json.loads(z.read(prefix + "MANIFEST.json"))
            found = manifest["collection_info"]["version"]
            if found != wanted:
                raise SystemExit("%s in %s has version %s, not %s" % (path, package, found, wanted))
            for name in z.namelist():
                inner = name[len(prefix):]
                if name.startswith(prefix) and inner and not name.endswith("/") and not inner.startswith(SKIPPED):
                    z.extract(name, target)


def copy_role(target):
    """The collection tokitaari.omb with only the role for Linux hosts."""
    source = os.path.join(REPO, "deploy", "ansible")
    folder = os.path.join(target, "ansible_collections", "tokitaari", "omb")
    os.makedirs(os.path.join(folder, "roles"))
    for name in ("galaxy.yml", "LICENSE", "meta"):
        path = os.path.join(source, name)
        (shutil.copytree if os.path.isdir(path) else shutil.copy)(path, os.path.join(folder, name))
    shutil.copytree(os.path.join(source, "roles", "omb_rhel"), os.path.join(folder, "roles", "omb_rhel"))


def copy_branding_example(target):
    """The branding example of the repository as a folder for [branding] in the answer file."""
    shutil.copytree(os.path.join(REPO, "dev", "branding-example"), target)
    with open(os.path.join(REPO, "config", "branding-example.yml"), encoding="utf-8") as f:
        text = f.read()
    # The installer sets the folder of the files itself. The comments at the start are for a run in the repository.
    text = re.sub(r"(?m)^ *assets-dir:.*\n", "", text[text.index("omb:"):])
    with open(os.path.join(target, "branding.yml"), "w", encoding="utf-8") as f:
        f.write("# Example branding of a company that does not exist. All settings: docs/configuration-reference.md,\n"
                "# \"Branding of the web UI\". The files are in the same folder as this file.\n" + text)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def pack(folder, archive):
    """Writes a tar.gz file. The same input gives the same bytes."""
    def clean(info):
        if "__pycache__" in info.name:
            return None
        info.uid = info.gid = info.mtime = 0
        info.uname = info.gname = ""
        info.mode = 0o755 if info.isdir() or info.mode & 0o100 else 0o644
        return info
    with open(archive, "wb") as raw, gzip.GzipFile(fileobj=raw, mode="wb", filename="", mtime=0, compresslevel=6) as z:
        with tarfile.open(fileobj=z, mode="w") as tar:
            tar.add(folder, arcname=os.path.basename(folder), filter=clean)


def build(out, digest, offline, cache, bridge_source, postgres_source, tls_verify=True, release=None):
    release = release or version()
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise SystemExit("--digest: use sha256:<64 hexadecimal digits>")
    name, tag, postgres_digest = postgres_image()
    images = {"bridge": {"name": BRIDGE, "tag": release, "digest": digest},
              "postgres": {"name": name, "tag": tag, "digest": postgres_digest}}
    sources = {"bridge": bridge_source, "postgres": postgres_source}
    os.makedirs(out, exist_ok=True)
    archives = []
    with tempfile.TemporaryDirectory() as work:
        folder = os.path.join(work, "omb-installer-" + release)
        os.makedirs(folder)
        for name in ("omb-install", "omb_install.py", "omb_install_kubernetes.py", "playbook.yml", "ansible.cfg", "README.txt", "answers-example.ini"):
            shutil.copy(os.path.join(SOURCE, name), folder)
        for name in ("LICENSE", "NOTICE"):
            shutil.copy(os.path.join(REPO, name), folder)
        shutil.copytree(CHART, os.path.join(folder, "chart"), ignore=shutil.ignore_patterns("tests"))
        copy_branding_example(os.path.join(folder, "branding-example"))
        copy_role(folder)
        fetch_collections(folder, cache)
        for arch in [None] + offline:
            data = {"version": release, "images": images}
            suffix = ""
            if arch:
                suffix = "-offline-" + arch
                data = {"version": release, "offline": arch, "images": {}}
                shutil.rmtree(os.path.join(folder, "images"), ignore_errors=True)
                os.makedirs(os.path.join(folder, "images"))
                for key, image in images.items():
                    file = "images/%s.tar" % key
                    copy_image(sources[key], image, arch, os.path.join(folder, file), tls_verify)
                    data["images"][key] = dict(image, file=file, sha256=sha256(os.path.join(folder, file)))
            with open(os.path.join(folder, "release.json"), "w") as f:
                json.dump(data, f, indent=2)
                f.write("\n")
            archive = os.path.join(out, "omb-installer-%s%s.tar.gz" % (release, suffix))
            pack(folder, archive)
            archives.append(archive)
            print("%s (%.1f MB)" % (archive, os.path.getsize(archive) / 1e6), flush=True)
    return archives


def copy_image(source, image, arch, file, tls_verify):
    """Copies the image of one processor type by its digest into a file for podman load."""
    subprocess.run(["skopeo", "copy", "-q", "--retry-times", "5", "--override-os", "linux", "--override-arch", arch,
                    "--src-tls-verify=" + ("true" if tls_verify else "false"),
                    "docker://%s@%s" % (source, image["digest"]),
                    "docker-archive:%s:%s:%s" % (file, image["name"], image["tag"])], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--digest", required=True, help="digest of the pushed bridge image")
    parser.add_argument("--out", default="dist")
    parser.add_argument("--offline", action="append", default=[], choices=["amd64", "arm64"])
    parser.add_argument("--cache", default=os.path.join(REPO, "target", "installer-cache"))
    # The workflows pull nothing from Docker Hub. The mirror has the same digest.
    parser.add_argument("--bridge-source", default=BRIDGE)
    parser.add_argument("--postgres-source", default="mirror.gcr.io/library/postgres")
    parser.add_argument("--no-tls-verify", action="store_true", help="for a local test registry")
    args = parser.parse_args()
    build(args.out, args.digest, args.offline, args.cache, args.bridge_source, args.postgres_source,
          not args.no_tls_verify)


if __name__ == "__main__":
    main()
