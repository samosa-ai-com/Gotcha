#!/usr/bin/env bash
# End-to-end checks for the VerifySamosaConfig Gradle guard in app/build.gradle.kts.
# Uses only non-routable RFC 6761 dummy values (*.test / localhost) — never real secrets.
#
# Usage:
#   testing/scripts/test_samosa_config_guard.sh
#   JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ANDROID_HOME=$HOME/Android/Sdk testing/scripts/test_samosa_config_guard.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

# Valid dummy values that are safe to commit and allowed by the guard (RFC 6761 .test).
VALID_API="https://api.gotcha-guard-check.test"
VALID_DASHBOARD="https://dashboard.gotcha-guard-check.test"
VALID_SKILL_HOST="skills.gotcha-guard-check.test"
VALID_WEB_CLIENT_ID="000000000000-guardcheck.apps.googleusercontent.com"

PASS=0
FAIL=0

run_case() {
    local name="$1"
    local expect="$2"       # pass | fail
    local expect_text="$3"  # substring expected in combined output (or empty)
    shift 3

    local output
    local rc=0
    output="$("$@" 2>&1)" || rc=$?

    local ok=true
    if [[ "$expect" == "pass" && "$rc" -ne 0 ]]; then
        ok=false
    elif [[ "$expect" == "fail" && "$rc" -eq 0 ]]; then
        ok=false
    elif [[ -n "$expect_text" && "$output" != *"$expect_text"* ]]; then
        ok=false
    fi

    if [[ "$ok" == true ]]; then
        echo "PASS: $name"
        PASS=$((PASS + 1))
    else
        echo "FAIL: $name (expected $expect, rc=$rc, missing='$expect_text')" >&2
        echo "$output" | tail -n 30 >&2
        echo "---" >&2
        FAIL=$((FAIL + 1))
    fi
}

# Run Gradle with an explicit clean SAMOSA_* environment so shell exports cannot pollute cases.
gradle_clean() {
    env -u SAMOSA_API_URL -u SAMOSA_DASHBOARD_URL -u SAMOSA_SKILL_HOST -u SAMOSA_WEB_CLIENT_ID "$@"
}

if [[ ! -f "$REPO_ROOT/local.properties" ]]; then
    run_case "unset defaults fail debug guard" fail "SAMOSA_API_URL still references the placeholder domain 'samosa-ai.example'." \
        gradle_clean ./gradlew --quiet :app:verifyDebugSamosaConfig

    run_case "unset defaults fail release guard" fail "SAMOSA_API_URL still references the placeholder domain 'samosa-ai.example'." \
        gradle_clean ./gradlew --quiet :app:verifyReleaseSamosaConfig

    run_case "unset defaults fail with allowPlaceholderSamosaConfig=false" fail "samosa-ai.example" \
        gradle_clean ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=false

    run_case "unset defaults fail with bare allowPlaceholderSamosaConfig" fail "samosa-ai.example" \
        gradle_clean ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig

    run_case "unset defaults pass with explicit opt-out and warn" pass "WARNING: Building debug APK with -PallowPlaceholderSamosaConfig=true" \
        gradle_clean ./gradlew :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true
else
    echo "SKIP: unset-default cases (local.properties exists in repo root)"
fi

run_case "blank SAMOSA_API_URL fails" fail "SAMOSA_API_URL is blank." \
    gradle_clean env SAMOSA_API_URL="" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "whitespace SAMOSA_API_URL fails" fail "SAMOSA_API_URL is blank." \
    gradle_clean env SAMOSA_API_URL="   " SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "samosa-ai.example SAMOSA_API_URL fails" fail "SAMOSA_API_URL still references the placeholder domain 'samosa-ai.example'." \
    gradle_clean env SAMOSA_API_URL="https://api.samosa-ai.example" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "uppercase api.example.com SAMOSA_API_URL fails" fail "API.EXAMPLE.COM" \
    gradle_clean env SAMOSA_API_URL="HTTPS://API.EXAMPLE.COM/" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "reserved .invalid SAMOSA_API_URL fails" fail "api.invalid" \
    gradle_clean env SAMOSA_API_URL="https://api.invalid" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "missing scheme SAMOSA_API_URL fails" fail "SAMOSA_API_URL must be an http(s) URL" \
    gradle_clean env SAMOSA_API_URL="api.gotcha-guard-check.test" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "leading/trailing whitespace SAMOSA_API_URL fails" fail "SAMOSA_API_URL has leading or trailing whitespace." \
    gradle_clean env SAMOSA_API_URL=" $VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "placeholder SAMOSA_DASHBOARD_URL fails" fail "SAMOSA_DASHBOARD_URL still references the placeholder domain 'samosa-ai.example'." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_DASHBOARD_URL="https://dashboard.samosa-ai.example" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "placeholder SAMOSA_SKILL_HOST fails" fail "SAMOSA_SKILL_HOST still references the placeholder domain 'samosa-ai.example'." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="samosa-ai.example" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "URL-form SAMOSA_SKILL_HOST fails" fail "SAMOSA_SKILL_HOST must be a bare hostname" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="https://skills.gotcha-guard-check.test" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "placeholder SAMOSA_WEB_CLIENT_ID fails on GitHub build" fail "SAMOSA_WEB_CLIENT_ID still uses a placeholder value." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="YOUR_GOOGLE_WEB_CLIENT_ID.apps.googleusercontent.com" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "valid config passes debug and release guards" pass "" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_DASHBOARD_URL="$VALID_DASHBOARD" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig :app:verifyReleaseSamosaConfig

run_case "localhost config passes debug guard" pass "" \
    gradle_clean env SAMOSA_API_URL="http://localhost:9000" SAMOSA_DASHBOARD_URL="http://localhost:9001" SAMOSA_SKILL_HOST="localhost" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "fdroid build allows placeholder SAMOSA_WEB_CLIENT_ID when API and skill host are valid" pass "" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="YOUR_GOOGLE_WEB_CLIENT_ID.apps.googleusercontent.com" \
    ./gradlew --quiet :app:verifyReleaseSamosaConfig -Pfdroid

run_case "fdroid build still rejects placeholder SAMOSA_API_URL" fail "SAMOSA_API_URL still references the placeholder domain 'samosa-ai.example'." \
    gradle_clean env SAMOSA_API_URL="https://api.samosa-ai.example" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" \
    ./gradlew --quiet :app:verifyReleaseSamosaConfig -Pfdroid

# Malformed shapes must fail BOTH without and with -PallowPlaceholderSamosaConfig=true.
run_case "SAMOSA_API_URL with path fails" fail "SAMOSA_API_URL must be an http(s) origin without a path." \
    gradle_clean env SAMOSA_API_URL="$VALID_API/v1" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "SAMOSA_API_URL with path fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without a path." \
    gradle_clean env SAMOSA_API_URL="$VALID_API/v1" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "placeholder SAMOSA_API_URL with path fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without a path." \
    gradle_clean env SAMOSA_API_URL="https://api.samosa-ai.example/v1" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_API_URL with trailing slash fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without a trailing slash." \
    gradle_clean env SAMOSA_API_URL="$VALID_API/" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_API_URL with query fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without a query string." \
    gradle_clean env SAMOSA_API_URL="$VALID_API?foo=bar" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_API_URL with empty query fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without a query string." \
    gradle_clean env SAMOSA_API_URL="$VALID_API?" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_API_URL with fragment fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without a fragment." \
    gradle_clean env SAMOSA_API_URL="$VALID_API#frag" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_API_URL with userinfo fails even with opt-out" fail "SAMOSA_API_URL must be an http(s) origin without userinfo." \
    gradle_clean env SAMOSA_API_URL="https://user:pass@api.gotcha-guard-check.test" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_API_URL with invalid port fails even with opt-out" fail "SAMOSA_API_URL has an invalid port." \
    gradle_clean env SAMOSA_API_URL="https://api.gotcha-guard-check.test:99999" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_DASHBOARD_URL with path fails even with opt-out" fail "SAMOSA_DASHBOARD_URL must be an http(s) origin without a path." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_DASHBOARD_URL="$VALID_DASHBOARD/login" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_SKILL_HOST with port fails" fail "SAMOSA_SKILL_HOST must be a bare hostname without a scheme, port, path, or whitespace." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="skills.gotcha-guard-check.test:8080" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "localhost SAMOSA_SKILL_HOST with port fails even with opt-out" fail "SAMOSA_SKILL_HOST must be a bare hostname without a scheme, port, path, or whitespace." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="localhost:3000" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_SKILL_HOST with invalid empty label fails even with opt-out" fail "SAMOSA_SKILL_HOST is not a valid hostname." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="skills..gotcha-guard-check.test" SAMOSA_WEB_CLIENT_ID="$VALID_WEB_CLIENT_ID" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_WEB_CLIENT_ID short junk fails" fail "SAMOSA_WEB_CLIENT_ID must match Google web OAuth format" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="abc" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig

run_case "SAMOSA_WEB_CLIENT_ID short junk fails even with opt-out" fail "SAMOSA_WEB_CLIENT_ID must match Google web OAuth format" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="abc" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_WEB_CLIENT_ID non-numeric prefix fails even with opt-out" fail "SAMOSA_WEB_CLIENT_ID must match Google web OAuth format" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="abc-123.apps.googleusercontent.com" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_WEB_CLIENT_ID non-alnum suffix fails even with opt-out" fail "SAMOSA_WEB_CLIENT_ID must match Google web OAuth format" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="123456-ab_c.apps.googleusercontent.com" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "SAMOSA_WEB_CLIENT_ID wrong domain suffix fails even with opt-out" fail "SAMOSA_WEB_CLIENT_ID must match Google web OAuth format" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="123456-abc.apps.googleusercontent.com.evil.test" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig -PallowPlaceholderSamosaConfig=true

run_case "fdroid build still rejects malformed SAMOSA_SKILL_HOST with port" fail "SAMOSA_SKILL_HOST must be a bare hostname without a scheme, port, path, or whitespace." \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_SKILL_HOST="skills.gotcha-guard-check.test:8080" \
    ./gradlew --quiet :app:verifyReleaseSamosaConfig -Pfdroid

run_case "real-shaped Google web client ID passes debug and release guards" pass "" \
    gradle_clean env SAMOSA_API_URL="$VALID_API" SAMOSA_DASHBOARD_URL="$VALID_DASHBOARD" SAMOSA_SKILL_HOST="$VALID_SKILL_HOST" SAMOSA_WEB_CLIENT_ID="123456789012-a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6.apps.googleusercontent.com" \
    ./gradlew --quiet :app:verifyDebugSamosaConfig :app:verifyReleaseSamosaConfig

echo
echo "Summary: $PASS passed, $FAIL failed"
[[ "$FAIL" -eq 0 ]]
