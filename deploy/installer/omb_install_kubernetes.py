"""The commands of omb-install --kubernetes. They run on a computer with helm and kubectl.

The installer keeps these objects in the namespace of the bridge:
  Helm release <release>             the chart from the folder "chart" next to this file
  Secret <release>-credentials       the passwords, and the password hashes of the web UI users
  ConfigMap <release>-branding       branding.yml of the web UI, only with branding
  ConfigMap <release>-branding-...   one for each logo, font or other branding file
  ConfigMap <release>-installer      the answers and the installed version, without passwords
Thus a different computer can do the next update.
"""
import base64
import hashlib
import json
import os
import re
import time

from omb_install import (BRANDING_SETTINGS, REMOVED, Answers, InstallError, Installer, bridge_config, confirm_deletion,
                         hash_variable, ignored_signals, important_lines)

DATABASE = "OMB_DB_PASSWORD"
# The chart reads these keys of the Secret itself. The others are more environment variables.
CHART_KEYS = {"RABBITMQ_PASSWORD", "IBMMQ_PASSWORD", DATABASE}
CNPG = "clusters.postgresql.cnpg.io"
# Kubernetes permits 1 MiB of data in one ConfigMap.
CONFIG_MAP_BYTES = 1024 * 1024


def helm_values(answers, image, secret, data, branding=""):
    """The values of the Helm chart. They have no passwords."""
    config = bridge_config(answers)
    if answers.yes("rabbitmq", "enabled") and answers.get("rabbitmq", "virtual-host") != "/":
        config += 'spring:\n  rabbitmq:\n    virtual-host: "%s"\n' % answers.get("rabbitmq", "virtual-host")
    values = {
        "image": {"repository": image["name"], "tag": image["tag"]},
        "configSource": "database",
        "config": config,
        "secrets": {"existingSecret": secret, "extraEnv": sorted(set(data) - CHART_KEYS)},
        # A changed password starts a new pod.
        "podAnnotations": {"omb.tokitaari.io/credentials-checksum": checksum(data)},
        "rabbitmq": {"enabled": answers.yes("rabbitmq", "enabled")},
        "ibmmq": {"enabled": answers.yes("ibmmq", "enabled")},
    }
    if answers.yes("rabbitmq", "enabled"):
        values["rabbitmq"].update(host=answers.get("rabbitmq", "host"), port=int(answers.get("rabbitmq", "port")),
                                  username=answers.get("rabbitmq", "user"))
    if answers.yes("ibmmq", "enabled"):
        values["ibmmq"].update(connName=answers.get("ibmmq", "connection"), queueManager=answers.get("ibmmq", "queue-manager"),
                               channel=answers.get("ibmmq", "channel"), username=answers.get("ibmmq", "user"))
    if answers.branding:
        values["branding"] = {"existingConfigMap": branding}
        others = [name for name in branding_maps(branding, answers.branding) if name != branding]
        if others:
            values["branding"]["existingConfigMaps"] = others
        # The bridge reads the files only at its start.
        values["podAnnotations"]["omb.tokitaari.io/branding-checksum"] = checksum(encoded(answers.branding))
    if answers.get("kubernetes", "image-pull-secret"):
        values["imagePullSecrets"] = [{"name": answers.get("kubernetes", "image-pull-secret")}]
    if answers.get("database", "type") == "external":
        values["postgresql"] = {"enabled": False}
        values["database"] = {"url": answers.get("database", "url"), "username": answers.get("database", "user")}
    else:
        values["postgresql"] = {"enabled": True, "instances": int(answers.get("kubernetes", "database-instances")),
                                "storage": {"size": answers.get("kubernetes", "database-size"),
                                            "storageClass": answers.get("kubernetes", "storage-class")}}
    return values


def file_map(branding, file):
    """The name of the ConfigMap of a file. A file name can have characters that Kubernetes refuses in a name."""
    if file == BRANDING_SETTINGS:
        return branding
    return "%s-%s" % (branding, hashlib.sha256(file.encode()).hexdigest()[:10])


def branding_maps(branding, files):
    """The names of the ConfigMaps with their data: one file in each, thus the limit is not for the sum."""
    return {file_map(branding, file): encoded({file: files[file]}) for file in sorted(files)}


def encoded(files):
    return {name: base64.b64encode(content).decode() for name, content in files.items()}


def checksum(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


class KubernetesInstaller(Installer):
    """The same questions, checks and commands as on a Linux host."""

    databases = ("external", "cloudnativepg")
    kubernetes = True

    def __init__(self, release, context=None, namespace="omb", name="omb", minutes=10, system=None, terminal=None):
        super().__init__(release, system, terminal)
        for label, value in (("--namespace", namespace), ("--release", name)):
            if not re.fullmatch(r"[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?", value):
                raise InstallError("%s %s: use lower-case letters, digits and -, not more than 40 characters" % (label, value))
        self.context, self.namespace, self.name, self.minutes = context, namespace, name, minutes
        self.credentials_name, self.config_map = name + "-credentials", name + "-installer"
        self.branding_name = name + "-branding"
        # The names that the templates of the chart make.
        self.deployment = name if "omb" in name else name + "-omb"
        self.cluster = self.deployment + "-db"
        self.files = None

    # Commands

    def call(self, cmd, input=None):
        try:
            return self.system.run(cmd, input=input)
        except FileNotFoundError:
            raise InstallError("the program %s is not installed on this computer" % cmd[0])

    def kubectl(self, *args, input=None):
        return self.call(["kubectl", "--context", self.context, "--namespace", self.namespace] + list(args), input)

    def helm(self, *args, input=None):
        return self.call(["helm", "--kube-context", self.context, "--namespace", self.namespace] + list(args), input)

    @staticmethod
    def need(result, message):
        if result.returncode != 0:
            lines = result.stderr.strip().splitlines()
            # Helm 4 writes log lines before the error, and the error can have more than one line.
            text = [line for line in lines if not line.startswith("level=")] or lines
            raise InstallError("%s: %s" % (message, re.sub(r"^Error: ", "", ". ".join(text))))
        return result.stdout

    def get(self, kind, name):
        """An object as dictionary, or None."""
        text = self.need(self.kubectl("get", kind, name, "--ignore-not-found", "--output", "json"),
                         "cannot read %s %s" % (kind, name))
        return json.loads(text) if text.strip() else None

    def put(self, kind, name, content, field="data", component=None):
        """Writes a Secret or a ConfigMap. The content goes through the input, not through the command line."""
        labels = {"app.kubernetes.io/instance": self.name, "app.kubernetes.io/managed-by": "omb-install"}
        if component:
            labels["app.kubernetes.io/component"] = component
        item = {"apiVersion": "v1", "kind": kind, field: content,
                "metadata": {"name": name, "namespace": self.namespace, "labels": labels}}
        # Server-side: no copy of the passwords in an annotation, and keys that are no longer used go away.
        self.need(self.kubectl("apply", "--server-side", "--force-conflicts", "--field-manager", "omb-install",
                               "--filename", "-", input=json.dumps(item)), "cannot write %s %s" % (kind, name))

    def find_context(self):
        if not self.context:
            self.context = self.need(self.call(["kubectl", "config", "current-context"]), "no cluster is selected").strip()

    # State

    def load(self):
        if self.files is None:
            self.find_context()
            self.files = (self.get("configmap", self.config_map) or {}).get("data") or {}
        return self.files

    def state(self):
        try:
            return json.loads(self.load().get("state.json", "{}"))
        except ValueError:
            raise InstallError("the ConfigMap %s is damaged" % self.config_map)

    def saved_answers(self):
        text = self.load().get("answers.ini")
        return Answers.parse(text, "saved answers") if text else None

    def write(self, name, text):
        self.load()[name] = text
        # "save" writes the state last.
        if name == "state.json":
            self.put("ConfigMap", self.config_map, self.files)

    def saved_branding_maps(self):
        """The names of the ConfigMaps of the branding with their data."""
        selector = "app.kubernetes.io/instance=%s,app.kubernetes.io/component=branding" % self.name
        items = json.loads(self.need(self.kubectl("get", "configmap", "--selector", selector, "--output", "json"),
                                     "cannot read the ConfigMaps of the branding"))["items"]
        # Version 0.5.0 kept all files in one ConfigMap without the label "component".
        first = self.get("configmap", self.branding_name)
        return {item["metadata"]["name"]: item.get("binaryData") or {} for item in ([first] if first else []) + items}

    def saved_branding(self):
        return {file: base64.b64decode(content) for data in self.saved_branding_maps().values() for file, content in data.items()}

    def write_branding_maps(self, maps):
        for name, data in maps.items():
            self.put("ConfigMap", name, data, "binaryData", "branding")

    def keep_branding_maps(self, maps):
        """Deletes the other ConfigMaps of the branding."""
        for name in self.saved_branding_maps():
            if name not in maps:
                self.delete("configmap", name)

    def secret_data(self):
        """The Base64 values of the Secret."""
        return (self.get("secret", self.credentials_name) or {}).get("data") or {}

    @staticmethod
    def key(variable):
        return DATABASE if variable == "DB_PASSWORD" else hash_variable(variable) or variable

    def secret_exists(self, variable):
        return self.key(variable) in self.secret_data() and self.is_usable(variable)

    def current_secret(self, variable):
        data = self.secret_data()
        if self.key(variable) not in data:
            raise InstallError("the Secret %s has no key %s. Run omb-install install --kubernetes" % (self.credentials_name, self.key(variable)))
        return base64.b64decode(data[self.key(variable)]).decode()

    def history(self):
        """The revisions of the Helm release, or an empty list."""
        result = self.helm("history", self.name, "--output", "json")
        if result.returncode != 0:
            if "not found" in result.stderr:
                return []
            raise InstallError("helm cannot read the release: " + result.stderr.strip())
        return json.loads(result.stdout)

    def known_state(self):
        state = self.state()
        if not state and self.history():
            raise InstallError("the Helm release %s exists, but this installer did not make it. "
                               "Change it with Helm, Argo CD or Ansible" % self.name)
        return state

    # Checks

    def check_host(self, checks):
        self.find_context()
        checks.ok("context %s, namespace %s, release %s" % (self.context, self.namespace, self.name))
        version = self.need(self.call(["helm", "version", "--template", "{{.Version}}"]), "helm does not run").strip()
        numbers = [int(n) for n in re.findall(r"\d+", version)[:2]]
        if numbers < [3, 8]:
            checks.error("helm %s: version 3.8 or later is necessary" % version)
        else:
            checks.ok("helm " + version)
        result = self.kubectl("version", "--output", "json")
        if result.returncode != 0:
            checks.error("no connection to the cluster: " + (result.stderr.strip().splitlines() or ["unknown"])[-1])
            return
        checks.ok("Kubernetes " + json.loads(result.stdout)["serverVersion"]["gitVersion"])
        needed = ["deployments.apps", "services", "configmaps", "secrets"]
        if not self.namespace_exists():
            needed.append("namespaces")
        missing = [kind for kind in needed if not self.allowed("create", kind)]
        if missing:
            checks.error("you do not have the permission to create: " + ", ".join(missing))
        else:
            checks.ok("permissions in the namespace " + self.namespace)

    def stop_after_errors(self, checks):
        if checks.errors:
            raise InstallError("%d check(s) failed. Nothing changed" % checks.errors)

    def allowed(self, verb, kind):
        return self.kubectl("auth", "can-i", verb, kind).stdout.strip() == "yes"

    def namespace_exists(self):
        return bool(self.kubectl("get", "namespace", self.namespace, "--ignore-not-found", "--output", "name").stdout.strip())

    def has_operator(self):
        return CNPG in self.kubectl("api-resources", "--api-group", "postgresql.cnpg.io", "--output", "name").stdout.split()

    def check_answers(self, checks, answers, previous=None):
        """The pod connects to the database and the message systems, not this computer. The start shows the result."""
        self.check_branding(checks, answers)
        if answers.yes("web", "https"):
            checks.warn("[web] https has no effect on Kubernetes. Put an ingress with TLS in front of the service")
        for file, content in answers.branding.items():
            if len(content) > CONFIG_MAP_BYTES:
                checks.error("the branding file %s has more than 1024 KB, the limit of a ConfigMap" % file)
        if answers.get("database", "type") == "external":
            checks.ok("the pod connects to %s. The start of the bridge shows the result" % answers.get("database", "url"))
        elif self.has_operator():
            checks.ok("the CloudNativePG operator is in the cluster")
        else:
            # "check" without answers examines both types of database.
            report = checks.error if answers.chosen else checks.warn
            report("the CloudNativePG operator is not in the cluster. Install it, or use an external database")
        pull = answers.get("kubernetes", "image-pull-secret")
        if pull and not self.kubectl("get", "secret", pull, "--ignore-not-found", "--output", "name").stdout.strip():
            checks.error("the Secret %s ([kubernetes] image-pull-secret) is not in the namespace" % pull)
        if self.release.offline and not answers.get("images", "bridge"):
            checks.warn("offline archive: copy the image to a registry of the cluster and set [images] bridge")

    def check_old_images(self, checks, state):
        """The cluster keeps the reference of the old image in the Helm revision."""

    # Install and update

    def show_plan(self, answers, given, new_database):
        say = self.terminal.say
        say("\nThe installer will do this in the cluster %s:" % self.context)
        if not self.namespace_exists():
            say("  - make the namespace %s" % self.namespace)
        say("  - store %d password(s) in the Secret %s" % (len(given), self.credentials_name) if given else "  - keep the current passwords")
        self.show_branding_plan(answers, "%d ConfigMap(s), one for each file" % len(answers.branding))
        say("  - install the Helm release %s with the image %s" % (self.name, self.release.references(answers)["bridge"]["reference"]))
        if answers.get("database", "type") == "cloudnativepg":
            say("  - make the database cluster %s with CloudNativePG" % self.cluster)
        say("  - wait until the bridge is ready (up to %d minutes)" % self.minutes)

    def show_update_plan(self, answers, old):
        say, new = self.terminal.say, self.release.version
        say("\nThe installer will do this in the cluster %s:" % self.context)
        if answers.get("database", "type") == "cloudnativepg":
            say("  - dump the database to a file in the current folder of this computer")
        say("  - install version %s with the current settings and passwords" % new)
        say("  - go back to version %s if version %s does not become ready" % (old, new))
        if answers.get("database", "type") == "external":
            say("The installer makes no dump of the external database. Make a backup of it first.")

    def apply(self, answers, given, new_database):
        self.terminal.say("\nInstallation")
        self.deploy(answers, self.credentials(answers, given), "installing")
        self.show_result(answers)
        self.terminal.say("Add the routes in the web UI under Configuration.")

    def apply_update(self, state, answers, old):
        say, new = self.terminal.say, self.release.version
        say("\nUpdate from %s to %s" % (old, new))
        credentials = self.credentials(answers, {})
        if answers.get("database", "type") == "cloudnativepg":
            say("  OK    database dump: " + self.dump(old))
        self.deploy(answers, credentials, "updating")
        self.show_result(answers)
        say("Version %s is installed." % new)

    def credentials(self, answers, given):
        """The Base64 values of the new Secret."""
        values = self.secrets(answers, given, False)
        data = dict(values["secrets"])
        if values["database_password"] is not None:
            data[DATABASE] = values["database_password"]
        return {name: base64.b64encode(value.encode()).decode() for name, value in data.items()}

    def deploy(self, answers, data, status):
        """Installs the chart. After a failure, the last revision that worked runs again with its passwords."""
        say, old_files, old_state = self.terminal.say, dict(self.load()), self.state()
        if not self.namespace_exists():
            self.need(self.kubectl("create", "namespace", self.namespace), "cannot make the namespace")
        old_data, old_branding, revision = self.secret_data(), self.saved_branding_maps(), self.good_revision()
        new_branding = branding_maps(self.branding_name, answers.branding)
        self.save(answers, status)
        try:
            say("  ...   Store the passwords")
            # The old pod can start again at any time, also after a run that was killed. Thus its passwords stay for now.
            self.put("Secret", self.credentials_name, dict(old_data, **data))
            if new_branding:
                say("  ...   Store the branding")
                self.write_branding_maps(new_branding)
            say("  ...   Install the Helm release and wait until the bridge is ready")
            values = helm_values(answers, self.release.references(answers)["bridge"], self.credentials_name, data, self.branding_name)
            self.need(self.helm("upgrade", self.name, os.path.join(self.release.folder, "chart"), "--install", "--wait",
                                "--timeout", "%dm" % self.minutes, "--values", "-", input=json.dumps(values)), "helm reports")
            if set(old_data) - set(data):
                self.put("Secret", self.credentials_name, data)
            self.save(answers, "installed")
            self.keep_branding_maps(new_branding)
        except (InstallError, KeyboardInterrupt, OSError) as error:
            reason = "stopped" if isinstance(error, KeyboardInterrupt) else str(error)
            with ignored_signals():
                self.show_failure()
                if revision is None or not old_state.get("completed") or old_state["status"] in REMOVED:
                    raise InstallError("the installation failed: %s. Correct the cause and run the same command again" % reason)
                self.return_to(revision, old_data, old_branding, old_files, reason, old_state["completed"])

    def good_revision(self):
        """The revision that runs. A run that was killed leaves a pending revision, which stops the next upgrade."""
        history = self.history()
        good = [h["revision"] for h in history if h["status"] == "deployed"]
        if history and history[-1]["status"].startswith("pending"):
            self.terminal.say("  ...   Remove the revision of a run that did not end")
            if good:
                # Do not wait: the Secret can have new passwords that do not agree with the old settings. The next
                # upgrade replaces this revision, and it waits.
                self.need(self.helm("rollback", self.name, str(good[-1])), "helm cannot go back")
                return self.history()[-1]["revision"]
            self.need(self.helm("uninstall", self.name, "--wait"), "helm cannot remove the release")
            return None
        return good[-1] if good else None

    def return_to(self, revision, data, branding, files, reason, version):
        self.terminal.say("\nGo back to version %s with its settings" % version)
        try:
            self.put("Secret", self.credentials_name, data)
            self.write_branding_maps(branding)
            self.keep_branding_maps(branding)
            self.need(self.helm("rollback", self.name, str(revision), "--wait", "--timeout", "%dm" % self.minutes), "helm reports")
        except InstallError as error:
            raise InstallError("%s. Version %s does not start: %s. Correct the cause and run the command again" % (reason, version, error))
        self.files = files
        state = dict(self.state(), status="installed", version=version)
        self.write("state.json", json.dumps(state, indent=2) + "\n")
        self.terminal.say("  OK    the bridge is ready")
        raise InstallError("the change failed: %s. Version %s runs again with its settings" % (reason, version))

    def show_failure(self):
        """The state of the pod, its events and the last lines of the bridge."""
        say, selector = self.terminal.say, "app.kubernetes.io/instance=" + self.name
        pods = self.kubectl("get", "pods", "--selector", selector).stdout
        events = self.kubectl("get", "events", "--field-selector", "type=Warning", "--sort-by", ".lastTimestamp",
                              "--output", "custom-columns=OBJECT:.involvedObject.name,REASON:.reason,MESSAGE:.message").stdout
        log = self.kubectl("logs", "--selector", selector, "--tail", "400", "--prefix=false").stdout
        for title, lines in (("Pods", important_lines(pods)), ("Warnings of the cluster", important_lines(events, 6)),
                             ("Last lines of the bridge", important_lines(log))):
            if lines:
                say("\n%s:" % title)
                for line in lines:
                    say("  | " + line)

    def dump(self, old):
        pod = self.need(self.kubectl("get", "pods", "--selector", "cnpg.io/cluster=%s,cnpg.io/instanceRole=primary" % self.cluster,
                                     "--output", "jsonpath={.items[*].metadata.name}"), "cannot find the database").split()
        if not pod:
            raise InstallError("the database cluster %s has no primary. Nothing changed" % self.cluster)
        path = os.path.abspath("omb-before-update-from-%s-to-%s-%s.dump" % (old, self.release.version, time.strftime("%Y%m%d-%H%M%S")))
        start = ["kubectl", "--context", self.context, "--namespace", self.namespace, "exec"]
        end = [pod[0], "--container", "postgres", "--"]
        for cmd, files in ((start + end + ["pg_dump", "--username", "postgres", "--dbname", "omb", "--format", "custom"], {"target": path}),
                           (start + ["--stdin"] + end + ["pg_restore", "--list"], {"source": path})):
            result = self.system.pipe(cmd, **files)
            if result.returncode != 0:
                if os.path.exists(path):
                    os.remove(path)
                raise InstallError("the database dump failed: %s. Nothing changed" % result.stderr.strip())
        return path

    def show_result(self, answers):
        say = self.terminal.say
        say("  OK    the bridge is ready")
        say("\nWeb UI: run this command, then open http://localhost:8080 (user %s)" % answers.get("web", "admin-user"))
        say("  kubectl --context %s -n %s port-forward service/%s 8080:8080" % (self.context, self.namespace, self.deployment))
        say("For other users, put an ingress with TLS in front of the service %s, port 8080." % self.deployment)

    # Status and uninstall

    def status(self):
        say, state = self.terminal.say, self.state()
        if not state:
            say("The installer has installed nothing in the namespace %s of %s." % (self.namespace, self.context))
            return False
        say("Cluster    %s, namespace %s, release %s" % (self.context, self.namespace, self.name))
        say("Version    %s (%s, %s)" % (state["version"], state["status"], state["changed"]))
        if state["status"] in REMOVED:
            say("The bridge is removed. The data of version %s is still in the cluster." % state["version"])
            return False
        history = self.history()
        helm = history[-1]["status"] if history else "not installed"
        ready = ((self.get("deployment", self.deployment) or {}).get("status") or {}).get("readyReplicas", 0) == 1
        say("Helm       %s" % helm)
        say("Ready      %s" % ("yes" if ready else "no (the pod does not run, or a connection is not available)"))
        good = state["status"] == "installed" and helm == "deployed" and ready
        if state["database"] == "cloudnativepg":
            cluster = self.get(CNPG, self.cluster) or {}
            wanted, found = cluster.get("spec", {}).get("instances", 0), cluster.get("status", {}).get("readyInstances", 0)
            say("Database   %d of %d instances are ready" % (found, wanted))
            good = good and wanted > 0 and found == wanted
        return good

    def uninstall(self, yes=False, delete_data=False):
        say = self.terminal.say
        state, answers = self.known_state(), self.saved_answers()
        if not state or not answers:
            raise InstallError("the installer has installed nothing in the namespace %s of %s" % (self.namespace, self.context))
        if delete_data and not self.terminal.interactive():
            raise InstallError("--delete-data needs a terminal for the second confirmation")
        own = state["database"] == "cloudnativepg"
        say("Open Message Bridge %s (%s)\n\nThe installer will do this in the cluster %s, namespace %s:"
            % (state["version"], state["status"], self.context, self.namespace))
        say("  - uninstall the Helm release %s" % self.name)
        say("  - remove the Secret %s with the passwords" % self.credentials_name)
        if delete_data:
            if own:
                say("  - DELETE the database cluster %s with the routes and the memory of delivered messages" % self.cluster)
            say("  - DELETE the saved answers and the branding (ConfigMaps %s and %s...)" % (self.config_map, self.branding_name))
        else:
            say("Not removed: the saved answers, the branding%s." % (" and the database cluster " + self.cluster if own else ""))
        if not own:
            say("The external database stays.")
        say("The namespace stays.")
        if not self.confirmed(yes, "uninstall"):
            return
        if delete_data and not confirm_deletion(self.terminal):
            say("Nothing changed.")
            return
        try:
            self.apply_uninstall(answers, state["version"], own, delete_data)
        except InstallError as error:
            raise InstallError("%s. Correct the cause and run omb-install uninstall --kubernetes again" % error)

    def apply_uninstall(self, answers, version, own, delete_data):
        say = self.terminal.say
        self.save(answers, "uninstalling", version)
        say("\n  ...   Uninstall the Helm release")
        if self.history():
            self.need(self.helm("uninstall", self.name, "--wait", "--timeout", "%dm" % self.minutes), "helm reports")
        self.delete("secret", self.credentials_name)
        if not delete_data:
            self.save(answers, "uninstalled", version)
            say("  OK    the bridge is removed\n\nThe data is still there. To use it again, run omb-install install --kubernetes.")
            return
        say("  ...   Delete the data")
        if own:
            self.delete(CNPG, self.cluster)
        self.keep_branding_maps({})
        self.delete("configmap", self.config_map)
        self.files = None
        say("  OK    the bridge and its data are removed")

    def delete(self, kind, name):
        self.need(self.kubectl("delete", kind, name, "--ignore-not-found", "--wait"), "cannot delete %s %s" % (kind, name))
