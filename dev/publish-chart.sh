#!/usr/bin/env bash
# Pushes a packaged Helm chart to an OCI registry and prints the pushed reference with its digest
# (<repository>/<chart>@sha256:...), which the release workflow signs with cosign. See docs/releasing.md.
# Usage: dev/publish-chart.sh <chart .tgz> <oci://registry/path> [--plain-http]
#   e.g. dev/publish-chart.sh dist/omb-0.3.0.tgz oci://ghcr.io/tokitaari/charts
# Log in first: helm registry login <registry>.
set -euo pipefail
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
chart=$1 repository=${2%/}
shift 2
output=$(helm push "$chart" "$repository" "$@" 2>&1) || { echo "$output" >&2; exit 1; }
echo "$output" >&2
# helm push prints "Pushed: <registry>/<path>/<chart>:<version>" and "Digest: sha256:...".
pushed=$(sed -n 's/^Pushed: //p' <<<"$output")
digest=$(sed -n 's/^Digest: //p' <<<"$output")
[ -n "$pushed" ] && [ -n "$digest" ] || { echo "ERROR: no reference or digest in the output of helm push" >&2; exit 1; }
echo "${pushed%:*}@$digest"
