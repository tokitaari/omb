#!/usr/bin/env bash
# Pushes a packaged Helm chart to an OCI registry. It shows the pushed reference with its digest
# (<repository>/<chart>@sha256:...), which the release workflow signs with cosign. See docs/releasing.md.
# Usage: dev/publish-chart.sh <chart .tgz> <oci://registry/path> [--plain-http]
#   dev/publish-chart.sh dist/omb-0.3.0.tgz oci://ghcr.io/tokitaari/charts
# Log in first: helm registry login <registry>.
# Sometimes ghcr.io refuses to tag a manifest that it received a short time before ("failed to
# perform "Tag" on destination: sha256:...: not found"). Thus the script tries a failed push again.
# It tries up to OMB_PUSH_ATTEMPTS times (default 5). Before each new try, it waits
# OMB_PUSH_RETRY_DELAY seconds (default 10) multiplied by the attempt number.
# A second push of the same chart is safe: the registry stores the same content under the same digest.
set -euo pipefail
[ $# -ge 2 ] || { sed -n '2,6p' "$0" >&2; exit 2; }
chart=$1 repository=${2%/}
shift 2
attempts=${OMB_PUSH_ATTEMPTS:-5} delay=${OMB_PUSH_RETRY_DELAY:-10}
attempt=1
until output=$(helm push "$chart" "$repository" "$@" 2>&1); do
    echo "$output" >&2
    if [ "$attempt" -ge "$attempts" ]; then
        echo "ERROR: helm push failed $attempts times" >&2
        exit 1
    fi
    echo "helm push failed (attempt $attempt of $attempts), trying again in $((delay * attempt)) s" >&2
    sleep $((delay * attempt))
    attempt=$((attempt + 1))
done
echo "$output" >&2
# helm push prints "Pushed: <registry>/<path>/<chart>:<version>" and "Digest: sha256:...".
pushed=$(sed -n 's/^Pushed: //p' <<<"$output")
digest=$(sed -n 's/^Digest: //p' <<<"$output")
[ -n "$pushed" ] && [ -n "$digest" ] || { echo "ERROR: no reference or digest in the output of helm push" >&2; exit 1; }
echo "${pushed%:*}@$digest"
