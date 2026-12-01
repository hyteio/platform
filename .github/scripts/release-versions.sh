#!/usr/bin/env bash
# Validates a release request and resolves its versions (release.yml, job "validate").
#
# Input (environment): BRANCH; optional RELEASE_VERSION, DEVELOPMENT_VERSION, LATEST (auto|true|false),
# and NOW (ISO year-week as YYWW, default: this week, for testing).
# Output: key=value lines appended to $GITHUB_OUTPUT (stdout when unset):
#   sha, release-version, development-version, tag, prerelease, latest
#
# Versions are X.Y.Z.hyte-YYWWN: two-digit ISO year, ISO week, one-digit sequence. A release keeps
# the branch's X.Y.Z line. The default next development version is the next sequence of the
# release's week if that week is this week (or later), else sequence 0 of this week.
set -euo pipefail

fail() { echo "::error::$*" >&2; exit 1; }

: "${BRANCH:?BRANCH is required}"
RELEASE_VERSION="${RELEASE_VERSION:-}"
DEVELOPMENT_VERSION="${DEVELOPMENT_VERSION:-}"
LATEST="${LATEST:-auto}"
NOW="${NOW:-$(date -u +%g%V)}"
OUT="${GITHUB_OUTPUT:-/dev/stdout}"

VERSION_RE='^([0-9]+\.[0-9]+\.[0-9]+)\.hyte-([0-9]{4})([0-9])$'

current=$(mvn -q help:evaluate -Dexpression=project.version -DforceStdout)
[[ "$current" == *-SNAPSHOT ]] || fail "$BRANCH is at $current, not a -SNAPSHOT version"
[[ "${current%-SNAPSHOT}" =~ $VERSION_RE ]] || fail "$BRANCH version $current is not X.Y.Z.hyte-YYWWN-SNAPSHOT"
line="${BASH_REMATCH[1]}"

release="${RELEASE_VERSION:-${current%-SNAPSHOT}}"
[[ "$release" =~ $VERSION_RE ]] || fail "release version $release is not X.Y.Z.hyte-YYWWN"
[[ "${BASH_REMATCH[1]}" == "$line" ]] || fail "release version $release leaves the branch's $line line"
release_week="${BASH_REMATCH[2]}"
release_seq="${BASH_REMATCH[3]}"

if [[ -z "$DEVELOPMENT_VERSION" ]]; then
    if [[ "$release_week" < "$NOW" ]]; then
        DEVELOPMENT_VERSION="$line.hyte-${NOW}0-SNAPSHOT"
    else
        (( release_seq < 9 )) || fail "no sequence left after $release in week $release_week: set development-version"
        DEVELOPMENT_VERSION="$line.hyte-${release_week}$((release_seq + 1))-SNAPSHOT"
    fi
fi
[[ "$DEVELOPMENT_VERSION" == *-SNAPSHOT && "${DEVELOPMENT_VERSION%-SNAPSHOT}" =~ $VERSION_RE ]] \
    || fail "development version $DEVELOPMENT_VERSION is not X.Y.Z.hyte-YYWWN-SNAPSHOT"
[[ "${BASH_REMATCH[1]}" == "$line" ]] || fail "development version $DEVELOPMENT_VERSION leaves the branch's $line line"
[[ "${BASH_REMATCH[2]}${BASH_REMATCH[3]}" > "$release_week$release_seq" ]] \
    || fail "development version $DEVELOPMENT_VERSION does not come after $release"

tag="v$release"
if git ls-remote --exit-code --tags origin "refs/tags/$tag" > /dev/null; then
    fail "tag $tag already exists"
fi
head_subject=$(git log -1 --format=%s)
[[ "$head_subject" != "[maven-release-plugin] prepare release"* ]] \
    || fail "$BRANCH ends with a half-finished release ($head_subject)"

if [[ "$BRANCH" == "main" || "$BRANCH" =~ ^v[0-9]+\.[0-9]+\.x$ ]]; then prerelease=false; else prerelease=true; fi
case "$LATEST" in
    auto) [[ "$BRANCH" == "main" ]] && latest=true || latest=false ;;
    true|false) latest="$LATEST" ;;
    *) fail "latest must be auto, true or false (got $LATEST)" ;;
esac

{
    echo "sha=$(git rev-parse HEAD)"
    echo "release-version=$release"
    echo "development-version=$DEVELOPMENT_VERSION"
    echo "tag=$tag"
    echo "prerelease=$prerelease"
    echo "latest=$latest"
} >> "$OUT"
echo "release $release from $BRANCH, next $DEVELOPMENT_VERSION, tag $tag, prerelease=$prerelease, latest=$latest" >&2
