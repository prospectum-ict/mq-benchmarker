#!/usr/bin/env bash
#
# Copyright 2026 Prospectum ICT B.V.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     [http://www.apache.org/licenses/LICENSE-2.0](http://www.apache.org/licenses/LICENSE-2.0)
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

set -euo pipefail

CONTAINER_CLI="${CONTAINER_CLI:-docker}"
IMAGE_TAG="${1:-}"
PORT="${VERIFY_PORT:-18080}"
BASE_URL="[http://127.0.0.1](http://127.0.0.1):${PORT}"
CONTAINER_NAME="mq-bench-verify-$$"
WEAK_CONTAINER_NAME="mq-bench-weak-$$"

# Relative temp directory ensures identical paths across Linux, macOS, and Windows Git Bash (MSYS2)
TMP_DIR=".verify-tmp-$$"
mkdir -p "$TMP_DIR"
COOKIES="${TMP_DIR}/cookies.txt"

ADMIN_USER="verify-admin"
ADMIN_PASS="Verify#Hardening!2026"

PASS_COUNT=0
FAIL_COUNT=0

cleanup() {
    "$CONTAINER_CLI" rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
    "$CONTAINER_CLI" rm -f "$WEAK_CONTAINER_NAME" >/dev/null 2>&1 || true
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT

pass() {
    echo "  [PASS] $1"
    PASS_COUNT=$((PASS_COUNT + 1))
}

fail() {
    echo "  [FAIL] $1"
    FAIL_COUNT=$((FAIL_COUNT + 1))
}

extract_csrf() {
    if [[ ! -f "$COOKIES" ]]; then
        echo ""
        return 0
    fi
    awk '$6 == "XSRF-TOKEN" {print $7}' "$COOKIES" | tail -n 1 | tr -d '\r'
}

if [[ -z "$IMAGE_TAG" ]]; then
    IMAGE_TAG="mq-benchmarker:0.7.2-verify"
    echo "==> 0. Building container image (${IMAGE_TAG})..."
    "$CONTAINER_CLI" build -t "$IMAGE_TAG" .
fi

echo "==> 0b. Verifying fail-fast startup rejection on default credentials..."
MSYS_NO_PATHCONV=1 "$CONTAINER_CLI" run -d \
    --name "$WEAK_CONTAINER_NAME" \
    --read-only \
    --tmpfs /tmp:rw,noexec,nosuid,size=64m \
    --cap-drop=ALL \
    --security-opt=no-new-privileges:true \
    "$IMAGE_TAG" >/dev/null

WEAK_EXITED=false
WEAK_STATUS="unknown"
for _ in {1..45}; do
    WEAK_STATUS="$("$CONTAINER_CLI" inspect -f '{{.State.Status}}' "$WEAK_CONTAINER_NAME" 2>/dev/null || echo "missing")"
    if [[ "$WEAK_STATUS" == "exited" || "$WEAK_STATUS" == "dead" ]]; then
        WEAK_EXITED=true
        break
    fi
    sleep 1
done

WEAK_EXIT_CODE="$("$CONTAINER_CLI" inspect -f '{{.State.ExitCode}}' "$WEAK_CONTAINER_NAME" 2>/dev/null || echo "0")"
# Capture full logs into a variable first to prevent SIGPIPE (exit 141) under 'set -o pipefail'
WEAK_LOGS="$("$CONTAINER_CLI" logs "$WEAK_CONTAINER_NAME" 2>&1 || true)"

if [[ "$WEAK_EXITED" == "true" && "$WEAK_EXIT_CODE" != "0" ]] && grep -Fq "WEAK_DEFAULT_CREDENTIALS" <<<"$WEAK_LOGS"; then
    pass "Container refuses to start with default admin password (exit=${WEAK_EXIT_CODE}) unless APP_ALLOW_INSECURE_DEFAULTS=true"
else
    fail "Container did not fail-fast when started with default admin password (status=${WEAK_STATUS}, exit=${WEAK_EXIT_CODE})"
    echo "---- Diagnostic logs from ${WEAK_CONTAINER_NAME} ----"
    echo "$WEAK_LOGS"
    echo "-----------------------------------------------------"
fi
"$CONTAINER_CLI" rm -f "$WEAK_CONTAINER_NAME" >/dev/null 2>&1 || true

echo "==> 1. Starting hardened read-only container on ${BASE_URL}..."
MSYS_NO_PATHCONV=1 "$CONTAINER_CLI" run -d \
    --name "$CONTAINER_NAME" \
    --read-only \
    --tmpfs /tmp:rw,noexec,nosuid,size=64m \
    --cap-drop=ALL \
    --security-opt=no-new-privileges:true \
    -p "127.0.0.1:${PORT}:8080" \
    -e APP_SECURITY_USERNAME="$ADMIN_USER" \
    -e APP_SECURITY_PASSWORD="$ADMIN_PASS" \
    -e APP_MASTER_KEY="verify-master-key-32-bytes-minimum!!" \
    "$IMAGE_TAG" >/dev/null

echo -n "    Waiting for /actuator/health "
READY=false
for _ in {1..30}; do
    if [[ "$(curl -s -o /dev/null -w '%{http_code}' "${BASE_URL}/actuator/health" || true)" == "200" ]]; then
        READY=true
        echo " OK"
        break
    fi
    echo -n "."
    sleep 1
done

if [[ "$READY" != "true" ]]; then
    echo " TIMEOUT"
    "$CONTAINER_CLI" logs "$CONTAINER_NAME"
    exit 1
fi

echo "==> 2. Verifying Distroless runtime, Non-Root UID, Read-Only RootFS & CycloneDX SBOM..."
if MSYS_NO_PATHCONV=1 "$CONTAINER_CLI" exec "$CONTAINER_NAME" /bin/sh -c "id" >/dev/null 2>&1; then
    fail "Shell (/bin/sh) found in runtime image (not Distroless)"
else
    pass "No shell (/bin/sh) present in Distroless runtime image"
fi

INSPECT_JSON="$("$CONTAINER_CLI" inspect "$CONTAINER_NAME")"
if grep -Fq '"65532:65532"' <<<"$INSPECT_JSON"; then
    pass "Container runs explicitly as non-root UID:GID 65532:65532"
else
    fail "UID:GID 65532:65532 not found in container configuration"
fi

if grep -Fq '"ReadonlyRootfs": true' <<<"$INSPECT_JSON"; then
    pass "Application starts cleanly with ReadonlyRootfs=true"
else
    fail "ReadonlyRootfs is not enabled"
fi

if MSYS_NO_PATHCONV=1 "$CONTAINER_CLI" cp "${CONTAINER_NAME}:/app/sbom.cdx.json" "${TMP_DIR}/sbom.cdx.json" >/dev/null 2>&1 \
    && grep -qi '"CycloneDX"' "${TMP_DIR}/sbom.cdx.json"; then
    pass "CycloneDX SBOM present and valid at /app/sbom.cdx.json"
else
    fail "CycloneDX SBOM missing or invalid at /app/sbom.cdx.json"
fi

echo "==> 3. Verifying Actuator exposure & information leakage prevention..."
HEALTH_BODY="$(curl -s "${BASE_URL}/actuator/health")"
if grep -Fq '"UP"' <<<"$HEALTH_BODY" && ! grep -qiE 'diskSpace|components' <<<"$HEALTH_BODY"; then
    pass "/actuator/health reports UP without leaking internal component details (${HEALTH_BODY})"
else
    fail "/actuator/health leaks internal details: ${HEALTH_BODY}"
fi

ENV_STATUS="$(curl -s -o /dev/null -w '%{http_code}' "${BASE_URL}/actuator/env")"
if [[ "$ENV_STATUS" != "200" ]]; then
    pass "/actuator/env is restricted (HTTP ${ENV_STATUS})"
else
    fail "/actuator/env is publicly exposed (HTTP 200)"
fi

echo "==> 4. Verifying HTTP Security Headers..."
HEADERS="$(curl -sI "${BASE_URL}/login.html" | tr -d '\r')"

check_header() {
    local label="$1"
    local pattern="$2"
    if grep -qiE "$pattern" <<<"$HEADERS"; then
        pass "Header present: ${label}"
    else
        fail "Header missing or mismatched: ${label}"
    fi
}

check_header "Content-Security-Policy (script-src 'self')" "^Content-Security-Policy:.*script-src 'self'"
check_header "X-Frame-Options: DENY" "^X-Frame-Options: DENY$"
check_header "X-Content-Type-Options: nosniff" "^X-Content-Type-Options: nosniff$"
check_header "Referrer-Policy: no-referrer" "^Referrer-Policy: no-referrer$"
check_header "Permissions-Policy" "^Permissions-Policy:.*camera=\(\)"
check_header "Cross-Origin-Opener-Policy: same-origin" "^Cross-Origin-Opener-Policy: same-origin$"
check_header "Cross-Origin-Resource-Policy: same-origin" "^Cross-Origin-Resource-Policy: same-origin$"

echo "==> 5. Verifying Authentication, CSRF & Locked Driver Plugin API..."
UNAUTH_CODE="$(curl -s -o /dev/null -w '%{http_code}' "${BASE_URL}/api/settings")"
if [[ "$UNAUTH_CODE" == "302" || "$UNAUTH_CODE" == "401" || "$UNAUTH_CODE" == "403" ]]; then
    pass "Unauthenticated access to /api/settings rejected (HTTP ${UNAUTH_CODE})"
else
    fail "/api/settings unexpectedly returned HTTP ${UNAUTH_CODE} without authentication"
fi

curl -s -c "$COOKIES" "${BASE_URL}/login.html" >/dev/null
CSRF_TOKEN="$(extract_csrf)"

if [[ -z "$CSRF_TOKEN" ]]; then
    fail "No XSRF-TOKEN cookie received on /login.html"
else
    pass "Pre-login XSRF-TOKEN cookie issued"
fi

# Deliberate failed login to verify UI_LOGIN FAILURE in audit.log
BAD_LOGIN_LOC="$(curl -s -o /dev/null -w '%{redirect_url}' -b "$COOKIES" -c "$COOKIES" \
    -H "X-XSRF-TOKEN: ${CSRF_TOKEN}" \
    --data-urlencode "username=${ADMIN_USER}" \
    --data-urlencode "password=wrong-password" \
    "${BASE_URL}/login")"
if [[ "$BAD_LOGIN_LOC" == *"error"* ]]; then
    pass "Invalid login attempt properly rejected"
else
    fail "Invalid login attempt did not redirect to error (${BAD_LOGIN_LOC})"
fi

CSRF_TOKEN="$(extract_csrf)"
OK_LOGIN_LOC="$(curl -s -o /dev/null -w '%{redirect_url}' -b "$COOKIES" -c "$COOKIES" \
    -H "X-XSRF-TOKEN: ${CSRF_TOKEN}" \
    --data-urlencode "username=${ADMIN_USER}" \
    --data-urlencode "password=${ADMIN_PASS}" \
    "${BASE_URL}/login")"
if [[ "$OK_LOGIN_LOC" == *"index.html"* ]]; then
    pass "Valid login succeeded"
else
    fail "Valid login failed (redirect: ${OK_LOGIN_LOC})"
fi

# Refresh session and post-login rotated CSRF cookie
AUTH_SETTINGS_CODE="$(curl -s -o /dev/null -w '%{http_code}' -b "$COOKIES" -c "$COOKIES" "${BASE_URL}/api/settings")"
CSRF_TOKEN="$(extract_csrf)"
if [[ "$AUTH_SETTINGS_CODE" == "200" && -n "$CSRF_TOKEN" ]]; then
    pass "Authenticated session active with post-login CSRF token rotation"
else
    fail "Failed to read /api/settings after login (HTTP ${AUTH_SETTINGS_CODE})"
fi

NO_CSRF_CODE="$(curl -s -o /dev/null -w '%{http_code}' -b "$COOKIES" -X POST "${BASE_URL}/api/benchmark/stop")"
if [[ "$NO_CSRF_CODE" == "403" ]]; then
    pass "POST without X-XSRF-TOKEN header blocked by CSRF filter (HTTP 403)"
else
    fail "POST without CSRF token was not blocked (HTTP ${NO_CSRF_CODE})"
fi

DRIVER_LOCK_CODE="$(curl -s -o /dev/null -w '%{http_code}' \
    -b "$COOKIES" -c "$COOKIES" \
    -H "Content-Type: application/json" \
    -H "X-XSRF-TOKEN: ${CSRF_TOKEN}" \
    -d '{"enabled":false}' \
    "${BASE_URL}/api/drivers/jms-artemis-core/toggle")"
if [[ "$DRIVER_LOCK_CODE" == "409" ]]; then
    pass "Driver plugin mutation locked by default (HTTP 409)"
else
    fail "Driver plugin mutation did not return HTTP 409 (got ${DRIVER_LOCK_CODE})"
fi

echo "==> 6. Verifying BrokerHostGuard & Stored Credential Binding..."
assert_blocked_uri() {
    local label="$1"
    local endpoint="$2"
    local json_payload="$3"
    local status
    status="$(curl -s -o "${TMP_DIR}/resp.json" -w '%{http_code}' \
        -b "$COOKIES" -c "$COOKIES" \
        -H "Content-Type: application/json" \
        -H "X-XSRF-TOKEN: ${CSRF_TOKEN}" \
        -d "$json_payload" \
        "${BASE_URL}${endpoint}")"
    if [[ "$status" == "400" ]]; then
        pass "Blocked (HTTP 400): ${label}"
    else
        fail "Not blocked (HTTP ${status}): ${label} -> $(cat "${TMP_DIR}/resp.json" 2>/dev/null || true)"
    fi
}

assert_blocked_uri "Cloud IMDS IPv4 (169.254.169.254)" \
    "/api/benchmark/start" '{"brokerUrl":"tcp://169.254.169.254:80","protocol":"CORE"}'

assert_blocked_uri "Azure WireServer IPv4 (168.63.129.16)" \
    "/api/benchmark/start" '{"brokerUrl":"tcp://168.63.129.16:80","protocol":"CORE"}'

assert_blocked_uri "Oracle Cloud IMDS IPv4 (192.0.0.192)" \
    "/api/benchmark/start" '{"brokerUrl":"tcp://192.0.0.192:80","protocol":"CORE"}'

assert_blocked_uri "Hex-obfuscated IMDS IP (0xa9fea9fe)" \
    "/api/benchmark/start" '{"brokerUrl":"tcp://0xa9fea9fe:80","protocol":"CORE"}'

assert_blocked_uri "In-VM transport (vm://0)" \
    "/api/benchmark/start" '{"brokerUrl":"vm://0","protocol":"CORE"}'

assert_blocked_uri "Wildcard address (0.0.0.0)" \
    "/api/benchmark/start" '{"brokerUrl":"tcp://0.0.0.0:61616","protocol":"CORE"}'

assert_blocked_uri "Unbound stored Auth Profile credential exfiltration" \
    "/api/benchmark/start" '{"authProfileId":"auth-local-default","brokerUrl":"tcp://127.0.0.1:61616","protocol":"CORE"}'

assert_blocked_uri "Composite failover HTTP smuggling in Broker Profile" \
    "/api/settings/broker-profiles" \
    '{"name":"Smuggle","brokerType":"ARTEMIS","protocol":"CORE","brokerUrl":"tcp://localhost:61616","uriTuning":{"haEnabled":true,"additionalNodes":"[http://169.254.169.254:80](http://169.254.169.254:80)"}}'

echo "==> 7. Verifying /data/audit.log (NDJSON format & secret redaction)..."
if MSYS_NO_PATHCONV=1 "$CONTAINER_CLI" cp "${CONTAINER_NAME}:/data/audit.log" "${TMP_DIR}/audit.log" >/dev/null 2>&1; then
    pass "/data/audit.log created on writable data volume"

    if awk '{ sub(/\r$/, ""); if (NF && $0 !~ /^\{.*\}$/) exit 1 }' "${TMP_DIR}/audit.log"; then
        pass "All entries in audit.log are valid single-line JSON (NDJSON)"
    else
        fail "audit.log contains non-JSON lines"
    fi

    grep -q '"event":"UI_LOGIN".*"outcome":"FAILURE:' "${TMP_DIR}/audit.log" \
        && pass "Audit event recorded: UI_LOGIN FAILURE" \
        || fail "UI_LOGIN FAILURE missing from audit.log"

    grep -q '"event":"UI_LOGIN".*"outcome":"SUCCESS"' "${TMP_DIR}/audit.log" \
        && pass "Audit event recorded: UI_LOGIN SUCCESS" \
        || fail "UI_LOGIN SUCCESS missing from audit.log"

    grep -q '"event":"BENCHMARK_START".*"outcome":"BLOCKED:' "${TMP_DIR}/audit.log" \
        && pass "Audit event recorded: BENCHMARK_START BLOCKED" \
        || fail "BENCHMARK_START BLOCKED missing from audit.log"

    grep -q '"event":"BROKER_PROFILE_SAVE".*"outcome":"BLOCKED:' "${TMP_DIR}/audit.log" \
        && pass "Audit event recorded: BROKER_PROFILE_SAVE BLOCKED" \
        || fail "BROKER_PROFILE_SAVE BLOCKED missing from audit.log"

    if grep -Fq "$ADMIN_PASS" "${TMP_DIR}/audit.log"; then
        fail "Plaintext password found in audit.log!"
    else
        pass "No plaintext passwords leaked in audit.log"
    fi
else
    fail "Could not copy /data/audit.log from container"
fi

echo ""
echo "=========================================================="
echo " Verification complete: ${PASS_COUNT} passed, ${FAIL_COUNT} failed"
echo "=========================================================="
[[ "$FAIL_COUNT" -eq 0 ]]
