#!/usr/bin/env bash
# Keeps the versions of the jar (pom.xml), the Helm chart (Chart.yaml), the Ansible collection, CHANGELOG.md and the git tag
# equal, and tells the release workflow when to release. See docs/releasing.md.
#
# Usage: dev/release.sh [-C <project folder>] <command>
#   version          print the version in pom.xml
#   check            check that pom.xml, Chart.yaml, the Ansible collection and CHANGELOG.md fit together
#   pr-check         check, and also fail if the version is already released (git tag exists)
#   plan             print "release" if CHANGELOG.md has a section for the version and its git tag
#                    does not exist yet, otherwise "none"
#   notes <version>  print the CHANGELOG.md section of a version (the text of its GitHub release)
#
# Runs with the bash 3.2 of macOS.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ "${1:-}" = "-C" ]; then
    ROOT="$2"
    shift 2
fi
COMMAND="${1:-}"

POM="$ROOT/pom.xml"
CHART="$ROOT/deploy/helm/omb/Chart.yaml"
CHANGELOG="$ROOT/CHANGELOG.md"
GALAXY="$ROOT/deploy/ansible/galaxy.yml"
SEMVER='^[0-9]+\.[0-9]+\.[0-9]+$'
ERRORS=0

error() {
    echo "ERROR: $*" >&2
    ERRORS=$((ERRORS + 1))
}

# The project version: the first <version> after <artifactId>omb</artifactId> (not the parent's).
pom_version() {
    awk '/<artifactId>omb<\/artifactId>/ { found = 1; next }
         found && /<version>/ { sub(/.*<version>/, ""); sub(/<\/version>.*/, ""); print; exit }' "$POM"
}

# A top-level key of Chart.yaml without quotes.
chart_value() {
    sed -n "s/^$1:[[:space:]]*//p" "$CHART" | head -n 1 | tr -d "\"' \r"
}

# A top-level key of a YAML file without quotes.
yaml_value() {
    sed -n "s/^$2:[[:space:]]*//p" "$1" | head -n 1 | tr -d "\"' \r"
}

# Released versions of the CHANGELOG, newest first ("## [1.2.3] - 2026-12-11").
released_versions() {
    sed -n 's/^## \[\([0-9][0-9.]*\)\] - [0-9]\{4\}-[0-9]\{2\}-[0-9]\{2\}[[:space:]]*$/\1/p' "$CHANGELOG"
}

# The lines between "## [<name>]" and the next "## [" heading or link definition, without leading
# and trailing blank lines.
section() {
    awk -v name="$1" '
        index($0, "## [" name "]") == 1 { inside = 1; next }
        inside && (/^## \[/ || /^\[[^]]*\]: /) { exit }
        inside { lines[++n] = $0 }
        END {
            first = 1; while (first <= n && lines[first] ~ /^[[:space:]]*$/) first++
            last = n; while (last >= first && lines[last] ~ /^[[:space:]]*$/) last--
            for (i = first; i <= last; i++) print lines[i]
        }' "$CHANGELOG"
}

# 0 if $1 > $2 (both MAJOR.MINOR.PATCH).
newer() {
    local IFS=.
    # shellcheck disable=SC2206
    local a=($1) b=($2)
    local i
    for i in 0 1 2; do
        [ "${a[$i]}" -gt "${b[$i]}" ] && return 0
        [ "${a[$i]}" -lt "${b[$i]}" ] && return 1
    done
    return 1
}

# The versions allowed after $1: PATCH, MINOR and MAJOR raised by one.
next_versions() {
    local IFS=.
    # shellcheck disable=SC2206
    local v=($1)
    echo "${v[0]}.${v[1]}.$((v[2] + 1)) ${v[0]}.$((v[1] + 1)).0 $((v[0] + 1)).0.0"
}

tag_exists() {
    [ -n "$(git -C "$ROOT" tag -l "$1")" ]
}

check() {
    local version chart_version app_version newest allowed
    version="$(pom_version)"
    if ! [[ "$version" =~ $SEMVER ]]; then
        error "pom.xml: version $version is not MAJOR.MINOR.PATCH (no -SNAPSHOT: the pom holds the next release version)."
    fi
    chart_version="$(chart_value version)"
    app_version="$(chart_value appVersion)"
    [ "$chart_version" = "$version" ] \
        || error "deploy/helm/omb/Chart.yaml: version $chart_version differs from pom.xml version $version."
    [ "$app_version" = "$version" ] \
        || error "deploy/helm/omb/Chart.yaml: appVersion $app_version differs from pom.xml version $version."
    # The Ansible collection deploys the image of its own version by default.
    if [ -f "$GALAXY" ]; then
        local galaxy_version role_version
        galaxy_version="$(yaml_value "$GALAXY" version)"
        [ "$galaxy_version" = "$version" ] \
            || error "deploy/ansible/galaxy.yml: version $galaxy_version differs from pom.xml version $version."
        local defaults
        for defaults in "$ROOT"/deploy/ansible/roles/*/defaults/main.yml; do
            [ -f "$defaults" ] || continue
            role_version="$(yaml_value "$defaults" omb_version)"
            [ "$role_version" = "$version" ] \
                || error "${defaults#"$ROOT"/}: omb_version $role_version differs from pom.xml version $version."
        done
    fi

    if ! grep -q '^## \[Unreleased\][[:space:]]*$' "$CHANGELOG"; then
        error "CHANGELOG.md: the section \"## [Unreleased]\" is missing."
    fi
    newest="$(released_versions | head -n 1)"
    if [ -n "$newest" ] && [[ "$version" =~ $SEMVER ]]; then
        if newer "$newest" "$version"; then
            error "CHANGELOG.md: version $newest is newer than the pom.xml version $version."
        elif [ "$newest" = "$version" ]; then
            if [ -n "$(section Unreleased)" ]; then
                error "CHANGELOG.md: entries are left under [Unreleased] although version $version is cut; move them to [$version]."
            fi
            local previous
            previous="$(released_versions | sed -n 2p)"
            if [ -n "$previous" ]; then
                allowed="$(next_versions "$previous")"
                case " $allowed " in
                    *" $version "*) ;;
                    *) error "pom.xml: version $version does not follow $previous; use one of $(echo "$allowed" | awk '{ print $1 ", " $2 " or " $3 }')." ;;
                esac
            fi
        else
            allowed="$(next_versions "$newest")"
            case " $allowed " in
                *" $version "*) ;;
                *) error "pom.xml: version $version does not follow the last release $newest; use one of $(echo "$allowed" | awk '{ print $1 ", " $2 " or " $3 }')." ;;
            esac
        fi
    fi
    local released
    for released in $(released_versions); do
        grep -q "^\[$released\]: https://" "$CHANGELOG" \
            || error "CHANGELOG.md: the link \"[$released]: https://...\" at the end is missing."
    done
    if [ -n "$newest" ]; then
        grep -q "^\[Unreleased\]: https://github.com/tokitaari/omb/compare/$newest\.\.\.HEAD$" "$CHANGELOG" \
            || error "CHANGELOG.md: the link \"[Unreleased]: https://github.com/tokitaari/omb/compare/$newest...HEAD\" at the end is missing."
    fi
    [ "$ERRORS" -eq 0 ]
}

case "$COMMAND" in
    version)
        pom_version
        ;;
    check)
        check || exit 1
        ;;
    pr-check)
        check || exit 1
        version="$(pom_version)"
        if tag_exists "$version"; then
            error "version $version is already released; raise it in pom.xml, deploy/helm/omb/Chart.yaml (version and appVersion) and deploy/ansible/galaxy.yml with omb_version in deploy/ansible/roles/*/defaults/main.yml, see docs/releasing.md."
            exit 1
        fi
        ;;
    plan)
        version="$(pom_version)"
        if released_versions | grep -qx "$version" && ! tag_exists "$version"; then
            echo release
        else
            echo none
        fi
        ;;
    notes)
        version="${2:-}"
        if [ -z "$version" ] || ! released_versions | grep -qx "$version"; then
            echo "ERROR: CHANGELOG.md has no section \"## [$version] - <date>\"." >&2
            exit 1
        fi
        section "$version"
        ;;
    *)
        echo "Usage: dev/release.sh [-C <project folder>] version|check|pr-check|plan|notes <version>" >&2
        exit 2
        ;;
esac
