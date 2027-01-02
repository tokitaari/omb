# Administration guide

This guide tells you how to do the daily tasks of Open Message Bridge (OMB) after the
installation. It is for admins and operators. For the installation, refer to the
[installation guide](installation-guide.md). For all configuration keys, refer to the
[configuration reference](configuration-reference.md).

## Contents

- [Where the configuration is](#where-the-configuration-is)
- [Add a route](#add-a-route)
- [Add a RabbitMQ or IBM MQ connection](#add-a-rabbitmq-or-ibm-mq-connection)
- [Add an SMB share or a Service Bus namespace](#add-an-smb-share-or-a-service-bus-namespace)
- [Add an SFTP server](#add-an-sftp-server)
- [Change the configuration in the web UI](#change-the-configuration-in-the-web-ui)
- [Change the configuration with the API](#change-the-configuration-with-the-api)
- [Set up TLS](#set-up-tls)
- [Renew a certificate](#renew-a-certificate)
- [Change a password](#change-a-password)
- [Manage users and roles](#manage-users-and-roles)
- [Stop and start a route](#stop-and-start-a-route)
- [Handle dead letters](#handle-dead-letters)
- [Answer a forensic request](#answer-a-forensic-request)
- [Brand the web UI](#brand-the-web-ui)
- [Monitor the bridge](#monitor-the-bridge)
- [Update and roll back](#update-and-roll-back)
- [Back up and restore](#back-up-and-restore)
- [Troubleshooting](#troubleshooting)

## Where the configuration is

The bridge has two configuration modes (`omb.config.source`, Helm value `configSource`). The mode
tells you where to make a change:

| Mode | Where you change routes and named connections | When the change takes effect |
|---|---|---|
| `file` (default) | In the configuration file: the Helm value `config`, the Ansible variable `omb_config`, or a file of the bridge | After the deployment. The pod restarts |
| `database` | In the web UI (*Configuration*) or with the API | Immediately. Only the changed routes restart |

These settings are always in the deployment, in both modes:

- The default RabbitMQ and IBM MQ connections (Helm values `rabbitmq` and `ibmmq`).
- The passwords (the Secret).
- Users, OIDC, branding and the other web UI settings.

## Add a route

1. Make sure that the connections of the source and the target exist. If not, add them first
   (refer to the sections that follow).
2. Write the route. Example:

```yaml
omb:
  routes:
    - id: orders
      source: {type: rabbitmq, queue: orders.in}
      target: {type: ibmmq, queue: ORDERS.OUT}
      redelivery: {max-redeliveries: 5}
      dead-letter: {type: rabbitmq, queue: orders.dlq}
```

3. Add the route:
   - File mode: add it to the configuration file and deploy the change.
   - Database mode: add it in the web UI (*Configuration* > route form) or with the API.
4. Make sure that the overview shows the route as *Started*.
5. Send a test message. Make sure that the counter *Delivered* increases.

NOTE: The bridge does not make queues, exchanges, topics or subscriptions. Make them in the
message system before you add the route. SMB and SFTP directories are the exception: the bridge makes them.

For all route keys, refer to the [configuration reference](configuration-reference.md#routes).

## Add a RabbitMQ or IBM MQ connection

You can add a RabbitMQ broker or an IBM MQ queue manager at a later time. There are two
procedures:

- **Turn on the default connection.** Use this procedure when the installation turned off the
  default connection (`rabbitmq.enabled: false` or `ibmmq.enabled: false`). Routes use the default
  connection when they have no `connection` key.
- **Add a named connection.** Use this procedure for a second broker or queue manager, or when you
  want a name for each connection. Routes use it with `connection: <name>`.

### Turn on the default connection on Kubernetes

1. Add the password to the Secret of the bridge. Use the key `RABBITMQ_PASSWORD` for RabbitMQ or
   `IBMMQ_PASSWORD` for IBM MQ. With the Ansible role, add the key to `omb_secrets`.
2. In the Helm values, turn on the connection and set its address. For RabbitMQ:

```yaml
rabbitmq:
  enabled: true
  host: rabbitmq.messaging.svc
  port: 5672
  username: omb
```

   For IBM MQ:

```yaml
ibmmq:
  enabled: true
  queueManager: QM1
  channel: DEV.APP.SVRCONN
  connName: mq01.example.com(1414)
  username: app
```

3. Deploy the change:
   - Helm: run `helm upgrade` with the changed values.
   - Argo CD: commit the changed values.
   - Ansible: put the values into `omb_helm_values` and run the playbook.

   The pod restarts.
4. Make sure that the overview shows the connection as UP. Readiness now also examines the
   connection (health component `rabbit` or `jms`).
5. Add routes that use the connection (refer to [Add a route](#add-a-route)). Do not set
   `connection` in these routes.

For TLS, also refer to [Set up TLS](#set-up-tls).

### Turn on the default connection on RHEL

1. Add the password to `omb_secrets` (`RABBITMQ_PASSWORD` or `IBMMQ_PASSWORD`).
2. In `omb_environment`, remove `OMB_RABBITMQ_ENABLED: "false"` or `OMB_IBMMQ_ENABLED: "false"`,
   if it is there. Set the address:
   - RabbitMQ: `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`.
   - IBM MQ: `IBMMQ_QMGR`, `IBMMQ_CHANNEL`, `IBMMQ_CONN_NAME`, `IBMMQ_USER`.
3. Run the playbook. The bridge restarts.
4. Do steps 4 and 5 of the Kubernetes procedure.

### Add a named connection

1. Select a name, for example `partner`. Names contain letters, digits, `-` and `_`. You cannot
   use the name `default`.
2. Add the password to the Secret of the bridge with a key of your choice, for example
   `OMB_RABBITMQ_PARTNER_PASSWORD`. Add the key to the Helm value `secrets.extraEnv` (Ansible: add
   it to `omb_secrets`). Then deploy the change. The pod restarts and gets the new variable.
3. Add the connection:
   - File mode: add it to the configuration file and deploy the change.
   - Database mode: in the web UI, open *Configuration* and add the connection in the connection
     form. Or use the API.

   Example:

```yaml
omb:
  rabbitmq:
    connections:
      partner:
        host: rmq.partner.local
        port: 5672
        username: omb
        password: ${OMB_RABBITMQ_PARTNER_PASSWORD}
  ibmmq:
    connections:
      central:
        queue-manager: QM2
        channel: DEV.APP.SVRCONN
        conn-name: mq2(1414)
        user: app
        password: ${OMB_IBMMQ_CENTRAL_PASSWORD}
```

4. In database mode, click *Test connections* before you apply the change.
5. Add routes that use the connection with `connection: partner`.
6. Make sure that the overview shows the connection (for example `rabbitmq:partner`) as UP.

For all keys of named connections, refer to the
[configuration reference](configuration-reference.md#named-rabbitmq-and-ibm-mq-connections).

## Add an SMB share or a Service Bus namespace

1. Add the password or the connection string to the Secret, for example `OMB_SMB_NAS_PASSWORD` or
   `OMB_SERVICEBUS_AZURE_CONNECTION_STRING`. Add the key to `secrets.extraEnv` and deploy the
   change. For Service Bus with Microsoft Entra ID, you do not need a connection string. Refer to
   the [configuration reference](configuration-reference.md#azure-service-bus).
2. Add the connection under `omb.smb.<name>` or `omb.servicebus.<name>`, in the configuration file
   or in the web UI:

```yaml
omb:
  smb:
    nas:
      host: nas.example.com
      share: Exchange
      username: omb
      password: ${OMB_SMB_NAS_PASSWORD}
  servicebus:
    azure:
      connection-string: ${OMB_SERVICEBUS_AZURE_CONNECTION_STRING}
```

3. Add routes with `connection: nas` or `connection: azure`.

For all keys, refer to the configuration reference:
[SMB shares](configuration-reference.md#smb-shares) and
[Azure Service Bus](configuration-reference.md#azure-service-bus).

## Add an SFTP server

1. Get the public host key of the server and compare its fingerprint with the operator of the server.
   Refer to [Host key of the server](configuration-reference.md#host-key-of-the-server).
2. To sign in with a password, add it to the Secret, for example `OMB_SFTP_PARTNER_PASSWORD`. Add the
   key to `secrets.extraEnv`. On Linux, add the variable with the installer.
3. To sign in with a private key:
   - Make a key with a password: `ssh-keygen -t ed25519 -f id_ed25519`.
   - Give the file `id_ed25519.pub` to the operator of the server.
   - On Kubernetes, make a Secret: `kubectl -n omb create secret generic partner-sftp --from-file=id_ed25519`.
     Add it under the Helm value `tls.secrets`, with `mountPath: /etc/omb/tls/partner-sftp`.
   - On Linux, copy the file: `sudo install -m 0644 id_ed25519 /etc/omb/tls/`. Then restart the bridge. Its path in the
     configuration is `/config/tls/id_ed25519`. With Ansible, use `omb_tls_files`.
   - Add the password of the key as in step 2, for example `OMB_SFTP_PARTNER_PRIVATE_KEY_PASSWORD`.
4. Add the connection under `omb.sftp.<name>`, in the configuration file or in the web UI. This example signs in
   with a private key:

   ![SFTP connection form with a private key](images/ui-sftp-connection.png)

5. Add routes with `type: sftp` and `connection: partner`. In the web UI, they stay in the draft.
6. Click *Test connections* on the page *Configuration*. The test uses only the connections of routes:

   ![Connection test with a correct login](images/ui-sftp-test.png)

   If the host key is incorrect, the test shows the fingerprint that the server has:

   ![Connection test with an incorrect host key](images/ui-sftp-host-key.png)

7. In the web UI, apply the draft.

CAUTION: On Linux, all users of the host can read the files in `/etc/omb/tls`. Thus always use a private
key with a password.

For all keys, refer to [SFTP servers](configuration-reference.md#sftp-servers).

## Change the configuration in the web UI

This procedure is for database mode. In file mode, the page can validate and export, but it
cannot apply a change. You must be an admin.

1. Open *Configuration*. The page operates on a draft. The route forms, the connection forms and
   the YAML/JSON text change only the draft.
2. Change the draft:
   - Use the forms for routes and connections.
   - Or edit the YAML or JSON text.
   - Or click *Import file* to load a YAML or JSON file into the draft.
3. Click *Validate*. The page shows the errors, or the changes and the diff to the active version.
4. Click *Test connections*. The bridge makes sure that each queue, exchange and share exists and
   that it can connect to it. It does not send messages. It uses RabbitMQ passive declarations,
   opens IBM MQ queues for browse or put, and logs in to SMB shares and SFTP servers.
5. Click *Apply* and write a comment. The draft becomes a new version.
6. Make sure that the overview shows the changed routes as *Started*.

The route form changes one route of the draft:

![Route form of the configuration editor](images/ui-config-route-form.png)

*Validate* shows the changes and the diff to the active version:

![Result of Validate with a diff](images/ui-config-validate.png)

The list of versions is at the end of the page. *show* opens a version with its diff and the
button to restore it:

![List of configuration versions](images/ui-config-versions.png)

![One version with its changes to the previous version](images/ui-config-version-diff.png)

```mermaid
flowchart LR
    draft["Draft:<br/>forms, YAML or JSON,<br/>Import file"] --> val["Validate:<br/>errors or diff"]
    val -- "errors" --> draft
    val --> test["Test connections"]
    test -- "failed" --> draft
    test --> apply["Apply with a comment"]
    apply --> ver[("New version")]
    ver --> run["Changed routes start again,<br/>other routes continue"]
    run -- "a route cannot start:<br/>HTTP 409, old routes stay" --> draft
    ver -. "restore an earlier version" .-> ver
```

Notes:

- The export links download the active configuration.
- The editor does not keep comments in the text. It writes the configuration in a standard form.
- To go back to an earlier version, restore it. It becomes a new version.

### TLS in the connection forms

The RabbitMQ and IBM MQ connection forms have a TLS section:

- *off*, *on* or *off, keep settings* (`enabled: false`).
- The CA as PEM file or truststore.
- The client certificate and key, or a keystore, for mutual TLS.
- The password references.
- *Verify the host name*.
- For IBM MQ: the cipher suite and the peer name.

![RabbitMQ connection form with the TLS section](images/ui-config-tls.png)

The connection lists show how each connection uses TLS, also the `default` connections.

When *Test connections* fails because of TLS, it tells the cause in plain words. Examples:

- The configured CA did not sign the server certificate.
- The host name is not in the server certificate.
- The server requires a client certificate.
- The port does not use TLS.
- What an IBM MQ reason code such as 2397 or 2398 means.

## Change the configuration with the API

This procedure is for database mode. You must be an admin. For scripts, use a bearer token
(refer to [Use the API from a script](#use-the-api-from-a-script)).

1. Export the active configuration:

```sh
curl -u ada:$PASSWORD http://localhost:8080/api/config > omb.yaml
```

2. Edit `omb.yaml`.
3. Validate the changed configuration, then apply it:

```sh
curl -u ada:$PASSWORD -H 'Content-Type: application/yaml' --data-binary @omb.yaml \
     http://localhost:8080/api/config/validate
curl -u ada:$PASSWORD -X PUT -H 'Content-Type: application/yaml' --data-binary @omb.yaml \
     'http://localhost:8080/api/config?comment=new+route+for+invoices'
```

For all API requests, refer to the
[configuration reference](configuration-reference.md#configuration-api).

### Use the API from a script

1. At the identity provider, make a client for the script with the admin role (refer to the
   [configuration reference](configuration-reference.md#api-access-for-scripts)).
2. Set the Helm values `api.jwt.issuerUri` and `api.jwt.audiences`.
3. In the script, get a token and send it:

```sh
TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=omb-deploy -d client_secret=$SECRET   https://keycloak.example.com/realms/acme/protocol/openid-connect/token | jq -r .access_token)
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/config > omb.yaml
```

4. When all scripts use tokens, turn off HTTP Basic: `api.basicAuth: false`.

## Set up TLS

1. Put the certificates into a Kubernetes Secret. A Secret of type `kubernetes.io/tls`, for
   example from cert-manager, has `ca.crt`, `tls.crt` and `tls.key`.
2. Add the Secret under the Helm value `tls.secrets`, with `secretName` and `mountPath`.
3. If a file has a password (PKCS12 file or encrypted key), add the password to the Secret of the
   bridge. Add the key to `secrets.extraEnv`.
4. Set the TLS settings of the connection:
   - Default connections: Helm values `rabbitmq.tls` and `ibmmq.tls`. For AMQPS, also set
     `rabbitmq.port: 5671`.
   - Named connections: the `tls` block of the connection, in the configuration or in the web UI.
5. Deploy the change.
6. Make sure that the overview shows the connection as UP.

For all TLS settings, refer to the
[configuration reference](configuration-reference.md#tls-for-rabbitmq-and-ibm-mq).

## Renew a certificate

The alert `OmbTlsCertificateExpiresSoon` starts 14 days before a certificate expires. The gauge
`omb_tls_certificate_expiry_seconds` shows the time that remains.

1. Replace the certificate files in the Secret (cert-manager does this automatically).
2. Restart the bridge: `kubectl rollout restart deployment/<release>`. In database mode, you can
   also apply a changed configuration. A connection loads its certificates when it opens.
3. Make sure that the gauge shows the new expiry date.

## Change a password

1. Change the password in the Secret of the bridge (or in `omb_secrets` with Ansible).
2. Restart the pod: `kubectl rollout restart deploy/omb`. The Ansible roles restart the bridge
   automatically.
3. Make sure that the overview shows all connections as UP.

## Manage users and roles

The bridge has three roles. A role includes the lower roles.

| Role | Can |
|---|---|
| `viewer` | Read the overview |
| `operator` | Also stop and start routes, search the message history, and resend, delete and download dead letters |
| `admin` | Also change the configuration, manage users and read the audit log |

### Local users

Use local users for scripts and emergency access. Use OIDC for persons.

There are two types of local users:

| Source | Where to change them | Where the bridge keeps them |
|---|---|---|
| Installation | Installer: answer file. Helm chart: Secret in `ui.usersSecret`. The page *Users* shows them as read-only | Configuration |
| Web UI | The page *Users*, only for admins | Table `OMB_USER` in PostgreSQL |

A user name can exist only one time. Capital and small letters are not different. Keep one administrator
in the installation. Nobody can block this user in the web UI by mistake.

#### Manage users in the web UI

![The page "Users"](images/ui-users.png)

*The page "Users" with local users, the test and external users.*

1. Open *Users*.
2. To add a user, enter a name, a password and a role. The password has 12 characters or more.
3. To change the role or the password, or to block or delete a user, select *Change*.

- A change takes effect immediately. It ends the open sessions of the user, and the user must log in again.
- You cannot change your own role, and you cannot block or delete yourself. This prevents that you lose the
  access.
- The audit log records each change with the name of the admin, but never a password.
- An update of the bridge keeps these users. The database backup contains them.

#### Test the access of a user

- **Local user:** enter the name and the password. The test shows whether the login works and which role the
  user has. It does not log the user in. Without a password, it shows only the role. After 5 wrong
  passwords, the test of this user is locked for 15 minutes. The login of the user is not locked.
- **External user:** enter the roles or groups that the identity provider sends for the user, one on each
  line. The test shows the role in the bridge, and which group gives it. The bridge cannot test the password
  of an external user.
- **External users who logged in:** the list shows the last login of each user, with the roles and groups that
  the bridge read. A user with *no role* logged in at the identity provider, but the bridge refused the
  access. Compare the groups with the settings on the page.

The list of external users contains personal data. *Remove* deletes an entry. The next login of the user makes
a new entry. The list does not contain clients that use API tokens.

#### Add users to the installation

If you installed the bridge with `omb-install`, add the users to its answer file (refer to
[Add more users](installation-guide.md#add-more-users)). If you use the Helm chart directly:

1. Make a password hash, for example with `htpasswd -bnBC 10 "" 'secret' | tr -d ':\n'`.
2. Write the user list into a file `users.yml` (refer to the
   [configuration reference](configuration-reference.md#local-users)).
3. Make a Secret with the key `users.yml` and set the Helm value `ui.usersSecret` to its name.
4. Deploy the change.

### OIDC login

1. At the identity provider, make a client for the bridge. Set the redirect URI to
   `https://<bridge host>/login/oauth2/code/sso`.
2. Add the client secret to the Secret of the bridge with the key `OIDC_CLIENT_SECRET`.
3. Set `ui.oidc.enabled=true`, `ui.oidc.issuerUri` and `ui.oidc.clientId`.
4. Map the roles or groups of the provider to the bridge roles (refer to the
   [configuration reference](configuration-reference.md#oidc-login)).
5. Deploy the change. The login page then shows "Log in with <client-name>".

![Login page with OIDC and local users](images/ui-login.png)

*The login page with OIDC (Keycloak) and the form for local users.*

## Stop and start a route

You must be an operator.

1. Open the overview.
2. Click *Stop* or *Start* on the route.

A stopped route reads no messages. It stays stopped after a restart of the bridge, until a user
starts it again.

![Routes table with one stopped route](images/ui-route-stopped.png)

*The route DPCU3-asb-to-smb is stopped. The button *Start* starts it again.*

## Handle dead letters

When the last retry of a message fails, the bridge moves the message to the dead-letter endpoint
of the route. The alert `OmbDeadLetters` starts. You must be an operator.

1. Open *Dead letters* for the route.
2. Read the failure details of each message: `ombDeadLetterReason` and `ombDeadLetterKind`.
   *Message error, not retried* means that the message itself causes the failure.
3. Correct the cause. Examples: start the target system, correct the queue name, or correct the
   route.
4. Do one of these steps for each message:
   - Click *Resend*. The bridge sends the message back to the end of the source of the route.
   - Click *Delete*.
   - Click *Download* to keep a copy of the original bytes.

![Dead letters of a route](images/ui-dead-letters.png)

*The dead letters of a route, with the failure reason and the content.*

The page shows binary content as a hex dump. The table under the content shows the headers of
the dead letter:

![A binary dead letter as hex dump with its headers](images/ui-dead-letter-hex.png)

The audit log keeps each view, download, resend and delete. For more data about dead letters,
refer to the [configuration reference](configuration-reference.md#dead-letters).

## Answer a forensic request

An application owner asks what occurred to a message. The [message
history](configuration-reference.md#message-history) has the answer, for a maximum of 90 days by
default.

1. Ask for the message id, the correlation id or the file name, and for the approximate time.
2. Log in to the web UI as `operator` or `admin`.
3. On the overview, select **History** in the row of the route. If you do not know the route, select
   *Message history* at the top, which searches all routes.
4. Set the time range. All times are in UTC. The page starts with the last 24 hours.
5. Write the message id, the correlation id or the file name, or a part of it. Then select **Search**.

   ![Message history with a search for one route](images/ui-message-history.png)

6. Select a message id to see all records of the message. The page also shows the messages with the
   same id, for example in the next route or after a resend.

   ![All records of one message that a user resent](images/ui-message-history-detail.png)

7. To send the list to the application owner, select **Export as CSV**. The file has the same filters
   and a maximum of 100,000 messages. If there are more, the name of the file ends with `-incomplete`.
   Then export shorter time ranges.
8. Before you answer, make sure that no records are missing. Look in the log of the bridge for
   `Cannot write to the message history` at that time. The log contains the record of each failed
   write. For a resend or a deletion, this record possibly has only the `dead_letter_id`, so look
   for that id too. On Kubernetes, the alert `OmbMessageHistoryGap` also shows failed writes, if
   `metrics.prometheusRule.enabled` was `true` at that time.
9. Make sure that the history was on at that time (`omb.message-history.enabled`), and that the bridge
   did not stop suddenly. If you are not sure, or if the log of that time is not available, tell the
   application owner that records can be missing.

`delivered` tells that the target accepted the message. It does not tell what the application did
with it.

The audit log records each search, each view of a message and each export, with the user and the filters.
File names and ids can contain personal data. Send only the lines that the application owner needs.

### Search in the database

As an alternative, use SQL, for example for more than 100,000 messages. The audit log does not record
these searches.

1. Open the database. On RHEL with the PostgreSQL container:

   ```sh
   sudo podman exec -it omb-postgres psql -U omb -d omb
   ```

2. Look for the message. Replace the route, the text and the time range, for example with
   `at BETWEEN '2026-12-01' AND '2026-12-03'`:

   ```sql
   SELECT at, event, message_id, target_message_id, source, target, attempts, error, username
   FROM omb_message_event
   WHERE route_id = 'my-route' AND at > now() - interval '7 days'
     AND (message_id LIKE '%order-4711%' OR correlation_id LIKE '%order-4711%')
   ORDER BY id;
   ```

3. If the message went through more than one route, look for its `target_message_id` in the column
   `message_id` of all routes.
4. To save the result as a CSV file on the host, close the database with `\q`. Then use the
   statement of step 2 without the semicolon:

   ```sh
   sudo podman exec omb-postgres psql -U omb -d omb -c "COPY (
     SELECT at, event, message_id, target_message_id, source, target, attempts, error, username
     FROM omb_message_event
     WHERE route_id = 'my-route' AND at > now() - interval '7 days'
       AND (message_id LIKE '%order-4711%' OR correlation_id LIKE '%order-4711%')
     ORDER BY id
   ) TO STDOUT WITH (FORMAT csv, HEADER)" > history.csv
   ```

## Brand the web UI

- With the installer `omb-install`, use a folder with your files (refer to the
  [installation guide](installation-guide.md#use-your-own-branding)).
- With the Ansible role `omb_rhel`, set `omb_branding_files` (refer to
  [its README](../deploy/ansible/README.md#variables)).
- With the Helm chart, do these steps:

1. Make a ConfigMap with the files (logo, favicon, fonts, custom CSS), for example
   `kubectl create configmap omb-branding --from-file=logo.svg --from-file=favicon.svg`. Kubernetes
   permits a maximum of 1 MiB of data in one ConfigMap.
2. Set `branding.existingConfigMap` to the name of the ConfigMap. The chart mounts it read-only at
   `/branding`. If all files together have more than 1 MiB, make one ConfigMap for each file. Then set
   the list `branding.existingConfigMaps`, for example `[omb-logo, omb-font]`.
3. Write the `omb.branding` settings into `branding.settings` (refer to the
   [configuration reference](configuration-reference.md#branding-of-the-web-ui)).
4. Deploy the change. A change to the settings restarts the pod.
5. After a change to the ConfigMap only, restart the pod with
   `kubectl rollout restart deployment/<release>`.
6. Look at the login page and the overview in light and dark mode.

![Overview with customer branding in light and dark mode](images/ui-branding.png)

*The example branding of `config/branding-example.yml`: logo, colors and the environment badge, in light mode (top) and dark mode (bottom).*

## Monitor the bridge

The overview shows the state of the connections and of each route, with its counters:

![Overview with connections and routes](images/ui-overview.png)

| What | Where |
|---|---|
| Health | `/actuator/health/liveness` and `/actuator/health/readiness` on port 8081 |
| Metrics | `/actuator/prometheus` on port 8081. Turn on `metrics.serviceMonitor.enabled` for a ServiceMonitor |
| Alerts | Turn on `metrics.prometheusRule.enabled`. Alerts: `OmbDeadLetters`, `OmbTlsCertificateExpiresSoon`, `OmbSmbClockOffset`, `OmbMessageHistoryGap` |
| Audit trail | Log lines of the logger `omb.audit`. With `logging.structured.format.console: ecs`, send them to your SIEM |
| Audit log in the web UI | *Audit log* (role `admin`) |

Important metrics: `omb_dead_letters_total`, `omb_dead_letters_expired_total`,
`omb_done_files_expired_total`, `omb_tls_certificate_expiry_seconds`,
`omb_smb_clock_offset_seconds`, `omb_message_history_failed_total`, `camel_exchanges_succeeded_total`.

The audit log shows each login and each change, with user and result:

![Audit log](images/ui-audit-log.png)

## Update and roll back

Before an update, read the release notes in [CHANGELOG.md](../CHANGELOG.md). Changes marked
**Breaking** can need changes to your configuration. Verify the new version (refer to the
[installation guide](installation-guide.md#verify-the-image-and-the-chart)).

### With Argo CD

1. To update, increase `targetRevision` in a pull request.
2. To roll back, decrease it again, or revert the commit. Argo CD installs the older chart with its
   image in the same way.

Notes:

- `ghcr.io/tokitaari/charts` has the chart from 0.3.0. Older versions are only attached to their
  GitHub releases.
- If `targetRevision` has a version that does not exist, Argo CD shows a `ComparisonError` ("not
  found"). It changes nothing in the cluster, and the running bridge continues to operate.
- The Argo CD button "History and Rollback" operates only while automated sync is off. Automated
  sync immediately brings back the state in Git. With GitOps, roll back in Git.

### With Helm or Ansible

1. Run `helm upgrade` with the new `--version`, or set `omb_version` and run the playbook.
2. To roll back, use `helm rollback`, or set the previous `omb_version`. The Ansible role
   `omb_kubernetes` rolls back automatically when the bridge does not become ready. The role
   `omb_rhel` does not. Set the previous `omb_version` and run the playbook again.

### With the installer

1. To update, run `sudo ./omb-install update` from the archive of the new version. The
   [installation guide](installation-guide.md#update-with-the-installer) has the details.
2. If the new version does not become healthy, the installer goes back to the old version
   automatically.
3. To roll back later, run `sudo ./omb-install update --allow-older` from the archive of the old
   version. The installer makes a dump first and keeps the current database.

On Kubernetes, add `--kubernetes` and do not use `sudo`. The
[installation guide](installation-guide.md#update-and-remove-the-bridge-on-kubernetes) has the
details.

### On RHEL with the Ansible role

`podman-auto-update.timer` updates the image each day. If the new container does not become
healthy, it rolls back. For controlled updates, set an exact `omb_version` and
`omb_auto_update: false`. Refer to [deploy/ansible/README.md](../deploy/ansible/README.md).

### Database migrations

The bridge updates its tables with Flyway when it starts. An existing database keeps its data.

An older version starts with the tables of a newer version and ignores the new tables. If a
release changes this, its entry in the changelog has the mark **Breaking**.

## Back up and restore

### Existing database

The owner of the database makes the backups.

### Built-in PostgreSQL on Kubernetes

To back up:

1. Install the [Barman Cloud plugin](https://cloudnative-pg.io/plugin-barman-cloud/). It needs
   cert-manager.
2. Make an `ObjectStore` for S3, Azure Blob Storage or Google Cloud Storage, with credentials and
   a retention policy.
3. Set `postgresql.backup.objectStore` to its name.

The plugin archives the WAL files continuously. A base backup runs immediately, and then on
`postgresql.backup.schedule` (default each day at 02:00; six fields, the first field for seconds).

To restore after a disaster:

1. Install into an empty namespace or with a new release name.
2. Set `postgresql.recovery.objectStore` and `recovery.serverName` (the name of the cluster in the
   backup). The new cluster starts from the latest backup.
3. To continue the backups into the same object store, give the new cluster a different
   `backup.serverName`.

### PostgreSQL container on RHEL

Refer to [deploy/ansible/README.md](../deploy/ansible/README.md#database). This is also correct for
the database container of the installer.

## Troubleshooting

| Problem | Cause and correction |
|---|---|
| The pod stays in `CreateContainerConfigError` | The Secret is missing, or a key is missing. Make the Secret with all necessary keys (refer to the [installation guide](installation-guide.md#passwords)). |
| The pod is not ready | A connection that a route uses, or the database, is not available. Look at the components of `/actuator/health` with an admin login. |
| The bridge does not start: `uses the default RabbitMQ connection, which is switched off` | A route uses a default connection that is off. Turn on the connection, or give the route a named connection. |
| The bridge does not start after a branding change | A color, text, link or file is not correct. The log shows the setting. |
| A route shows *Stopped* | A user stopped it. Start it in the overview. |
| Messages go to the dead-letter endpoint | Refer to [Handle dead letters](#handle-dead-letters). |
| *Test connections* shows a TLS failure | Read the message. It tells the cause (refer to [TLS in the connection forms](#tls-in-the-connection-forms)). |
| Login refused with 403 | The user has no bridge role. Examine the role mapping of the provider. |
| "Too many failed logins" | Wait 15 minutes, or restart the pod. The locks are in memory. |
