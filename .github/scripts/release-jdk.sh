#!/usr/bin/env bash
# Picks the JDKs for the line being released (release.yml, job "validate").
#
# Run from the root of the branch being released. Reads hyte.jdk.version, the Java level the line
# is compiled for, from its pom.xml.
# Output: key=value lines appended to $GITHUB_OUTPUT (stdout when unset):
#   build-jdk          the JDK Maven runs on for the build and the release
#   it-vendors, it-jdks   the integration test matrix (empty = the branch's .github/jdk-matrix.json)
#   it-maven-on-test-jdk  true when the line's tests run on Maven's own JDK
#
# The 4.4 lines are compiled for Java 11 and Karaf 4.4 runs on Java 11 to 21. Their integration
# tests skip themselves when Maven runs on a newer JDK, so Maven has to run on the JDK under test.
set -euo pipefail

OUT="${GITHUB_OUTPUT:-/dev/stdout}"
level=$(sed -n 's:.*<hyte\.jdk\.version>\([0-9]*\)</hyte\.jdk\.version>.*:\1:p' pom.xml | head -1)

case "$level" in
    11) build=17 vendors=temurin jdks=17,21 on_test_jdk=true ;;
    17) build=25 vendors='' jdks='' on_test_jdk=false ;;
    *) echo "::error::no JDKs known for hyte.jdk.version '$level' in pom.xml" >&2; exit 1 ;;
esac

{
    echo "build-jdk=$build"
    echo "it-vendors=$vendors"
    echo "it-jdks=$jdks"
    echo "it-maven-on-test-jdk=$on_test_jdk"
} >> "$OUT"
