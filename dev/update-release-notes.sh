#!/usr/bin/env bash
# Puts the current CHANGELOG.md section of each version on its GitHub release page.
#
# The release workflow writes the release notes one time, when it creates the release. When the
# CHANGELOG text of a released version changes later, the release page keeps the old text. This
# script replaces the notes part of the page with the current section. It keeps the
# "### Installation" block that the release workflow added after the notes.
#
# Usage: dev/update-release-notes.sh [--dry-run] [<version>...]
#   Without versions, the script uses each released version of CHANGELOG.md.
#   --dry-run shows the differences and changes no page.
# Needs: gh with a token that can edit releases (GH_TOKEN), and GITHUB_REPOSITORY (owner/name).
# The workflow .github/workflows/release-notes.yml runs this script. See docs/releasing.md.
set -euo pipefail

cd "$(dirname "$0")/.."
repo="${GITHUB_REPOSITORY:?Set GITHUB_REPOSITORY to owner/name}"

dry_run=false
if [ "${1:-}" = "--dry-run" ]; then
    dry_run=true
    shift
fi

versions=("$@")
if [ ${#versions[@]} -eq 0 ]; then
    while IFS= read -r v; do
        versions+=("$v")
    done < <(sed -n 's/^## \[\([0-9][0-9.]*\)\] - [0-9-]*[[:space:]]*$/\1/p' CHANGELOG.md)
fi

# Stop before the first change when a version has no CHANGELOG section.
for v in "${versions[@]}"; do
    dev/release.sh notes "$v" > /dev/null
done

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

for v in "${versions[@]}"; do
    if ! gh api "repos/$repo/releases/tags/$v" --jq .body > "$work/old" 2> "$work/err"; then
        if grep -q "Not Found" "$work/err"; then
            echo "$v: no release page"
            continue
        fi
        cat "$work/err" >&2
        exit 1
    fi

    # The Installation block starts at the line "### Installation" and goes to the end.
    tr -d '\r' < "$work/old" \
        | awk 'found || /^### Installation[[:space:]]*$/ { found = 1; print }' > "$work/installation"

    dev/release.sh notes "$v" > "$work/new"
    if [ -s "$work/installation" ]; then
        printf '\n' >> "$work/new"
        cat "$work/installation" >> "$work/new"
    fi

    # Compare without trailing blank lines and line ends.
    normalize() { sed -e 's/\r$//' "$1" | sed -e :a -e '/^\n*$/{$d;N;ba' -e '}'; }
    if [ "$(normalize "$work/old")" = "$(normalize "$work/new")" ]; then
        echo "$v: no change"
        continue
    fi

    if $dry_run; then
        echo "$v: dry run, the page gets these changes:"
        diff -u "$work/old" "$work/new" || true
        continue
    fi

    id="$(gh api "repos/$repo/releases/tags/$v" --jq .id)"
    gh api -X PATCH "repos/$repo/releases/$id" -f body="$(normalize "$work/new")" > /dev/null
    echo "$v: updated"
done
