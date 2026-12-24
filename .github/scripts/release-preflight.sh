#!/usr/bin/env bash
# Checks the release credentials and prerequisites before anything is built or tested
# (release.yml, job "preflight"), so a missing or wrong secret fails in a minute, not after the
# tests and the release build.
#
# Input (environment):
#   CENTRAL_USERNAME, CENTRAL_PASSWORD   Central Portal user token (organization secrets)
#   GPG_PRIVATE_KEY, GPG_PASSPHRASE      release signing key (environment "release")
#   RELEASE_VERSION                      the version about to be released
#   BRANCH                               the branch the release commits and tag are pushed to
#   GITHUB_REPOSITORY                    owner/repo
#   GH_TOKEN                             optional: a token that can read the repository's rules
# Optional: CENTRAL_URL, CENTRAL_NAMESPACE (io.hyte.platform), CENTRAL_ARTIFACT (hyte-runtime),
#   GPG_MIN_DAYS (30), GPG_SIGNING_KEY (HYTE's signing key for releases from GitHub), GITHUB_API_URL.
#
# Checks: every secret is set (no surrounding whitespace in the Central token); Central accepts
# the token and RELEASE_VERSION is not already published; the GPG key imports, is not expiring,
# is the one for releases from GitHub, and signs with GPG_PASSPHRASE; the signing key is on a
# keyserver Central reads; no branch or tag rule rejects the release push of github-actions[bot].
# Runs every check and fails at the end if any failed. Never prints a secret value. Writes a
# results table to $GITHUB_STEP_SUMMARY when set.
set -uo pipefail

CENTRAL_URL="${CENTRAL_URL:-https://central.sonatype.com}"
CENTRAL_NAMESPACE="${CENTRAL_NAMESPACE:-io.hyte.platform}"
CENTRAL_ARTIFACT="${CENTRAL_ARTIFACT:-hyte-runtime}"
GPG_MIN_DAYS="${GPG_MIN_DAYS:-30}"
# "HYTE Releases <ci@hyte.io>" (F1EA7850812B08390A5B216C323625BF9E6CF88F) has one signing key per use, so a
# signature shows where a release came from. This is the one for releases from GitHub.
GPG_SIGNING_KEY="${GPG_SIGNING_KEY:-2ABA5E3C42D8260A487012D870376D59A266DE11}"
GITHUB_API_URL="${GITHUB_API_URL:-https://api.github.com}"
: "${RELEASE_VERSION:?RELEASE_VERSION is required}"
: "${BRANCH:?BRANCH is required}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"

work=$(mktemp -d)
trap 'GNUPGHOME="$work/gnupg" gpgconf --kill gpg-agent >/dev/null 2>&1; rm -rf "$work"' EXIT

failures=0
rows=()
pass() { rows+=("| $1 | ok | $2 |"); echo "ok   $1: $2"; }
fail() { rows+=("| $1 | **FAILED** | $2 |"); echo "::error title=release preflight: $1::$2"; failures=$((failures + 1)); }

# curl with headers read from a file, so a credential never appears on a command line
curl_with_header() { # header-file output-file url [curl args...]
    local header=$1 out=$2 url=$3; shift 3
    # prints the HTTP status, 000 when the request failed (details in $work/curl.err)
    curl -sS --max-time 30 -o "$out" -w '%{http_code}' -H "@$header" "$@" "$url" 2>"$work/curl.err"
}
fmt_date() { date -u -d "@$1" +%F 2>/dev/null || date -u -r "$1" +%F; }

# --- 1. secrets present -------------------------------------------------------------------------
secret_set() { # name where [no-surrounding-whitespace]
    local value="${!1:-}"
    if [[ -z "$value" ]]; then
        fail "$1" "empty or not set: check $2"
        return 1
    fi
    if [[ -n "${3:-}" && ( "$value" =~ ^[[:space:]] || "$value" =~ [[:space:]]$ ) ]]; then
        fail "$1" "has leading or trailing whitespace (a pasted newline?): re-enter the value"
        return 1
    fi
    pass "$1" "set"
}
central_ok=true
gpg_ok=true
for name in CENTRAL_USERNAME CENTRAL_PASSWORD; do
    secret_set "$name" "the organization secret $name exists and its repository access includes ${GITHUB_REPOSITORY#*/}" \
        trim || central_ok=false
done
secret_set GPG_PRIVATE_KEY "the secret GPG_PRIVATE_KEY in environment \"release\"" || gpg_ok=false
secret_set GPG_PASSPHRASE "the secret GPG_PASSPHRASE in environment \"release\"" || gpg_ok=false
if $gpg_ok && [[ "$GPG_PRIVATE_KEY" != *"-----BEGIN PGP PRIVATE KEY BLOCK-----"* ]]; then
    fail GPG_PRIVATE_KEY "not an armored private key (gpg --armor --export-secret-keys <key-id>)"
    gpg_ok=false
fi

# --- 2. Central accepts the token; the version is not published yet ------------------------------
if $central_ok; then
    bearer=$(printf '%s:%s' "$CENTRAL_USERNAME" "$CENTRAL_PASSWORD" | base64 | tr -d '\n')
    [[ "${GITHUB_ACTIONS:-}" == "true" ]] && echo "::add-mask::$bearer"
    printf 'Authorization: Bearer %s\n' "$bearer" > "$work/central.header"
    code=$(curl_with_header "$work/central.header" "$work/central.json" \
        "$CENTRAL_URL/api/v1/publisher/published" --get \
        --data-urlencode "namespace=$CENTRAL_NAMESPACE" --data-urlencode "name=$CENTRAL_ARTIFACT" \
        --data-urlencode "version=$RELEASE_VERSION")
    case "$code" in
        200)
            # not `.published // empty`: jq's // treats false like a missing value
            published=$(jq -r '.published | tostring' "$work/central.json" 2>/dev/null)
            case "$published" in
                false) pass "Central token" "accepted; $CENTRAL_NAMESPACE:$CENTRAL_ARTIFACT:$RELEASE_VERSION is not published yet" ;;
                true) fail "Central version" "$CENTRAL_NAMESPACE:$CENTRAL_ARTIFACT:$RELEASE_VERSION is already published; Central releases are immutable: release another version" ;;
                *) fail "Central token" "accepted, but the published check answered unexpectedly: $(head -c 200 "$work/central.json")" ;;
            esac ;;
        401|403) fail "Central token" "rejected (HTTP $code): CENTRAL_USERNAME/CENTRAL_PASSWORD must be a current user token from central.sonatype.com (Generate User Token), not the login" ;;
        000) fail "Central token" "could not reach $CENTRAL_URL: $(head -c 200 "$work/curl.err")" ;;
        *) fail "Central token" "unexpected HTTP $code from $CENTRAL_URL: $(head -c 200 "$work/central.json")" ;;
    esac
fi

# --- 3. the GPG key imports, is not expiring, and signs with the passphrase ----------------------
signing_fpr=""
if $gpg_ok; then
    export GNUPGHOME="$work/gnupg"
    mkdir -m 700 "$GNUPGHOME"
    if ! printf '%s\n' "$GPG_PRIVATE_KEY" | gpg --batch --quiet --import 2>"$work/import.log"; then
        fail "GPG key" "does not import: $(grep -v -i passphrase "$work/import.log" | head -c 300)"
    else
        echo "HYTE release preflight" > "$work/data"
        if ! printf '%s' "$GPG_PASSPHRASE" | gpg --batch --quiet --pinentry-mode loopback \
                --passphrase-fd 0 --armor --detach-sign -o "$work/data.asc" "$work/data" 2>"$work/sign.log"; then
            fail "GPG signing" "cannot sign with GPG_PASSPHRASE (wrong passphrase, or no signing key): $(head -c 300 "$work/sign.log")"
        elif ! gpg --batch --status-fd 1 --verify "$work/data.asc" "$work/data" >"$work/verify.status" 2>/dev/null; then
            fail "GPG signing" "the test signature does not verify"
        else
            # VALIDSIG <signing key fpr> ... <primary key fpr>
            read -r signing_fpr primary_fpr < <(awk '$2=="VALIDSIG"{print $3, $NF}' "$work/verify.status")
            # expiry of the signing key and of its primary key (empty field = never)
            expiry=$(gpg --batch --with-colons --list-keys "$primary_fpr" | awk -F: -v sig="$signing_fpr" '
                $1=="pub" { pexp=$7 } $1=="pub"||$1=="sub" { kexp=$7 }
                $1=="fpr" && $10==sig { sexp=kexp }
                END { e=sexp; if (pexp!="" && (e=="" || pexp<e)) e=pexp; print e }')
            now=$(date +%s)
            if [[ "$signing_fpr" != "$GPG_SIGNING_KEY" ]]; then
                fail "GPG key" "GPG_PRIVATE_KEY signs with $signing_fpr, not with the key for releases from GitHub, $GPG_SIGNING_KEY"
            elif [[ -z "$expiry" ]]; then
                pass "GPG signing" "signs with key $signing_fpr (primary $primary_fpr), no expiry"
            elif (( expiry < now + GPG_MIN_DAYS * 86400 )); then
                fail "GPG key" "signing key $signing_fpr expires within $GPG_MIN_DAYS days ($(fmt_date "$expiry")): extend it and re-publish the public key"
            else
                pass "GPG signing" "signs with key $signing_fpr (primary $primary_fpr), expires $(fmt_date "$expiry")"
            fi
        fi
    fi
fi

# --- 4. the signing key is on a keyserver Central reads ------------------------------------------
if [[ -n "$signing_fpr" ]]; then
    : > "$work/none.header"
    found=()
    misses=()
    for server in "https://keyserver.ubuntu.com/pks/lookup?op=get&options=mr&search=0x$primary_fpr" \
                  "https://keys.openpgp.org/vks/v1/by-fingerprint/$primary_fpr"; do
        host=${server#https://}; host=${host%%/*}
        code=$(curl_with_header "$work/none.header" "$work/pub.asc" "$server")
        if [[ "$code" != 200 ]]; then
            misses+=("$host: HTTP $code")
        elif gpg --batch --with-colons --show-keys "$work/pub.asc" 2>/dev/null \
                | awk -F: -v sig="$signing_fpr" '$1=="fpr" && $10==sig { ok=1 } END { exit !ok }'; then
            found+=("$host")
        else
            misses+=("$host: the published key lacks signing key $signing_fpr")
        fi
    done
    if (( ${#found[@]} )); then
        pass "GPG public key" "on ${found[*]}"
    else
        fail "GPG public key" "not found on a keyserver Central reads (${misses[*]}): gpg --keyserver keyserver.ubuntu.com --send-keys $primary_fpr"
    fi
fi

# --- 5. no branch or tag rule rejects the push of github-actions[bot] ----------------------------
: > "$work/github.header"
[[ -n "${GH_TOKEN:-}" ]] && printf 'Authorization: Bearer %s\n' "$GH_TOKEN" > "$work/github.header"
github_get() { # path output-file
    curl_with_header "$work/github.header" "$2" "$GITHUB_API_URL$1" -H "Accept: application/vnd.github+json"
}
branch_uri=$(jq -rn --arg b "$BRANCH" '$b|@uri')
code=$(github_get "/repos/$GITHUB_REPOSITORY/rules/branches/$branch_uri" "$work/branch-rules.json")
if [[ "$code" != 200 ]]; then
    fail "branch rules" "cannot read the rules of $BRANCH (HTTP $code)"
else
    blocking=$(jq -r '[.[].type | select(IN("pull_request","required_signatures","required_status_checks",
        "required_deployments","update","merge_queue"))] | unique | join(", ")' "$work/branch-rules.json")
    code=$(github_get "/repos/$GITHUB_REPOSITORY/branches/$branch_uri" "$work/branch.json")
    classic=$(jq -r 'if .protected then (.protection.required_status_checks.enforcement_level // "off") else "none" end' \
        "$work/branch.json" 2>/dev/null)
    if [[ -n "$blocking" ]]; then
        fail "branch rules" "rules on $BRANCH reject a direct push by github-actions[bot]: $blocking"
    elif [[ "$code" == 200 && "$classic" != "none" && "$classic" != "off" ]]; then
        fail "branch rules" "branch protection on $BRANCH requires status checks; the release commits are pushed directly"
    elif [[ "$code" == 200 && "$classic" == "off" ]]; then
        pass "branch rules" "$BRANCH is protected (no required status checks): the push fails if that protection requires pull requests or signed commits"
    else
        pass "branch rules" "no rule on $BRANCH rejects the release push"
    fi
fi
code=$(github_get "/repos/$GITHUB_REPOSITORY/rulesets?targets=tag&includes_parents=true&per_page=100" "$work/rulesets.json")
if [[ "$code" != 200 ]]; then
    fail "tag rules" "cannot list the tag rulesets (HTTP $code)"
else
    tag_blocking=()
    for id in $(jq -r '.[] | select(.target=="tag" and .enforcement=="active") | .id' "$work/rulesets.json"); do
        github_get "/repos/$GITHUB_REPOSITORY/rulesets/$id" "$work/ruleset.json" > /dev/null
        types=$(jq -r '[.rules[]?.type | select(IN("creation","required_signatures","update"))] | join(", ")' "$work/ruleset.json")
        [[ -n "$types" ]] && tag_blocking+=("$(jq -r .name "$work/ruleset.json") ($types)")
    done
    if (( ${#tag_blocking[@]} )); then
        fail "tag rules" "tag rulesets may reject the release tag from github-actions[bot]: ${tag_blocking[*]}"
    else
        pass "tag rules" "no active tag ruleset restricts creating the release tag"
    fi
fi

# --- result --------------------------------------------------------------------------------------
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    {
        echo "### Release preflight: $RELEASE_VERSION from \`$BRANCH\`"
        echo "| check | result | detail |"
        echo "|---|---|---|"
        printf '%s\n' "${rows[@]}"
    } >> "$GITHUB_STEP_SUMMARY"
fi
if (( failures )); then
    echo "release preflight: $failures check(s) failed" >&2
    exit 1
fi
echo "release preflight: all checks passed"
