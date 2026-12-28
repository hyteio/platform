#!/usr/bin/env bash
# Checks that every module under bundles/ is excluded from the Maven Central deployment
# (release.yml, job "validate"): the release profile's central-publishing-maven-plugin lists them in
# <excludeArtifacts> by exact artifactId, so a new bundles/ module that is not listed would be
# published (and, as a re-pack with no sources of its own, fail Central's sources/javadoc rule).
# Also fails on a listed artifactId that no bundles/ module has (a renamed or removed module).
#
# Run from the repository root. No input; exits non-zero with the differences.
set -euo pipefail

fail() { echo "::error::$*" >&2; exit 1; }

if [[ ! -d bundles ]]; then
    echo "this line has no bundles/ modules"
    exit 0
fi

# a module's own artifactId: the first <artifactId> outside <parent>
modules=$(find bundles -name pom.xml -not -path '*/target/*' -print0 \
    | xargs -0 perl -0ne 's/<parent>.*?<\/parent>//s; print "$1\n" if /<artifactId>([^<]+)<\/artifactId>/' \
    | sort)
excluded=$(perl -0ne 'print "$1\n" while /<excludeArtifact>([^<]+)<\/excludeArtifact>/g' pom.xml | sort)

[[ -n "$modules" ]] || fail "no modules found under bundles/"
missing=$(comm -23 <(echo "$modules") <(echo "$excluded"))
stale=$(comm -13 <(echo "$modules") <(echo "$excluded"))

[[ -z "$missing" ]] || fail "bundles/ modules not excluded from publishing (add to <excludeArtifacts> in pom.xml): $(echo $missing)"
[[ -z "$stale" ]] || fail "<excludeArtifacts> in pom.xml lists artifactIds no bundles/ module has: $(echo $stale)"
echo "the $(echo "$modules" | wc -l | tr -d ' ') bundles/ artifacts are excluded from publishing"
