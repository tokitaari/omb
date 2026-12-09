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
