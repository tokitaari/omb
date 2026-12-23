{{- define "omb.name" -}}
{{- .Chart.Name | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "omb.fullname" -}}
{{- if contains .Chart.Name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name .Chart.Name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{- define "omb.labels" -}}
app.kubernetes.io/name: {{ include "omb.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end -}}

{{- define "omb.selectorLabels" -}}
app.kubernetes.io/name: {{ include "omb.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "omb.secretName" -}}
{{- default (include "omb.fullname" .) .Values.secrets.existingSecret -}}
{{- end -}}

{{/* Where the route configuration comes from: file or database. */}}
{{- define "omb.configSource" -}}
{{- if not (has .Values.configSource (list "file" "database")) -}}
{{- fail (printf "configSource must be file or database, not %q" .Values.configSource) -}}
{{- end -}}
{{- .Values.configSource -}}
{{- end -}}

{{/* Whether the default RabbitMQ connection is used: rabbitmq.enabled, true unless set to false. */}}
{{- define "omb.rabbitmqEnabled" -}}
{{- if eq (toString .Values.rabbitmq.enabled) "false" }}false{{ else }}true{{ end }}
{{- end }}

{{/* Whether the default IBM MQ connection is used: ibmmq.enabled, true unless set to false. */}}
{{- define "omb.ibmmqEnabled" -}}
{{- if eq (toString .Values.ibmmq.enabled) "false" }}false{{ else }}true{{ end }}
{{- end }}

{{/* Name of the built-in PostgreSQL cluster (CloudNativePG), also the prefix of its services and secrets. */}}
{{- define "omb.postgresqlName" -}}
{{- printf "%s-db" (include "omb.fullname" .) | trunc 50 | trimSuffix "-" -}}
{{- end -}}

{{/* Server name of the built-in PostgreSQL in the backup object store. */}}
{{- define "omb.postgresqlBackupServerName" -}}
{{- .Values.postgresql.backup.serverName | default (include "omb.postgresqlName" .) -}}
{{- end -}}

{{/* Whether the chart is installed on OpenShift: openshift true or false, or auto-detected. */}}
{{- define "omb.openshift" -}}
{{- if eq (toString .Values.openshift) "auto" -}}
{{- or (.Capabilities.APIVersions.Has "security.openshift.io/v1") (.Capabilities.APIVersions.Has "security.openshift.io/v1/SecurityContextConstraints") -}}
{{- else -}}
{{- eq (toString .Values.openshift) "true" -}}
{{- end -}}
{{- end -}}

{{/* Pod security context; on OpenShift without fixed ids, which restricted-v2 assigns itself. */}}
{{- define "omb.podSecurityContext" -}}
{{- $context := deepCopy .Values.podSecurityContext -}}
{{- if eq (include "omb.openshift" .) "true" -}}
{{- $context = omit $context "runAsUser" "runAsGroup" "fsGroup" -}}
{{- end -}}
{{- toYaml $context -}}
{{- end -}}

{{/*
The names of the ConfigMaps with branding files, with spaces between them. Empty without branding files.
*/}}
{{- define "omb.brandingConfigMaps" -}}
{{- prepend (.Values.branding.existingConfigMaps | default list) .Values.branding.existingConfigMap | compact | join " " -}}
{{- end }}
