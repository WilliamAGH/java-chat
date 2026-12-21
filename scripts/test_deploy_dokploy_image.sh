#!/usr/bin/env bash

set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

fail_test() {
    printf 'FAIL: %s\n' "$1" >&2
    exit 1
}

assert_contains() {
    local haystack="$1"
    local needle="$2"
    local label="$3"
    if [[ "$haystack" != *"$needle"* ]]; then
        fail_test "$label (expected substring: $needle)"
    fi
}

assert_not_contains() {
    local haystack="$1"
    local needle="$2"
    local label="$3"
    if [[ "$haystack" == *"$needle"* ]]; then
        fail_test "$label (unexpected substring: $needle)"
    fi
}

WORK_ROOT="$(mktemp -d /tmp/ddi.XXXXXX)"
cleanup() {
    rm -rf "$WORK_ROOT"
}
trap cleanup EXIT INT TERM

TEST_DIGEST="$(printf 'a%.0s' {1..64})"
TEST_COMMIT="7e858a3c8084ec4fbb98c8fe668ffd808c2a1d66"
TEST_OLD_COMMIT="1111111111111111111111111111111111111111"

create_fixture() {
    local fixture_name="$1"
    local probe_mode="${2:-delay1}"
    local fixture_dir="$WORK_ROOT/$fixture_name"
    local stub_bin="$fixture_dir/bin"
    local call_log="$fixture_dir/calls.log"
    local probe_counter="$fixture_dir/probe.count"

    mkdir -p "$stub_bin"
    : >"$call_log"
    printf '0\n' >"$probe_counter"

    cat >"$stub_bin/sleep" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF

    cat >"$stub_bin/curl" <<EOF
#!/usr/bin/env bash
set -euo pipefail
printf 'curl %s\n' "\$*" >> "\$CALL_LOG"
output_file=""
url=""
previous=""
for arg in "\$@"; do
  if [[ "\$previous" == "--output" ]]; then
    output_file="\$arg"
  fi
  if [[ "\$arg" == https://* ]]; then
    url="\$arg"
  fi
  previous="\$arg"
done

case "\$url" in
  *"/api/application.one"*)
    printf '{"applicationId":"app-1","sourceType":"docker","registryId":"reg-1","dockerImage":"registry.example.test/java-chat/java-chat:previous","labelsSwarm":{}}' >"\$output_file"
    printf '200'
    ;;
  *"/api/application.update"*)
    printf '{"updated":true}' >"\$output_file"
    printf '200'
    ;;
  *"/api/application.deploy"*)
    printf '{"deploymentId":"dep-1"}' >"\$output_file"
    printf '200'
    ;;
  *"/api/deployment.all"*)
    printf '[{"deploymentId":"dep-1","status":"done"}]' >"\$output_file"
    printf '200'
    ;;
  *"/actuator/info")
    count="\$(cat "${probe_counter}")"
    count=\$((count + 1))
    printf '%s\n' "\$count" >"${probe_counter}"
    case "${probe_mode}" in
      delay1)
        if (( count <= 1 )); then
          printf '{"deployment":{"commit":"${TEST_OLD_COMMIT}"}}' >"\$output_file"
        else
          printf '{"deployment":{"commit":"${TEST_COMMIT}"}}' >"\$output_file"
        fi
        printf '200'
        ;;
      immediate)
        printf '{"deployment":{"commit":"${TEST_COMMIT}"}}' >"\$output_file"
        printf '200'
        ;;
      forbidden)
        printf 'Forbidden' >"\$output_file"
        printf '403'
        ;;
      *)
        printf 'unexpected probe mode: ${probe_mode}\n' >&2
        exit 1
        ;;
    esac
    ;;
  *)
    printf 'unexpected curl URL: %s\n' "\$url" >&2
    exit 1
    ;;
esac
EOF

    chmod +x "$stub_bin"/*
    printf '%s\n' "$fixture_dir"
}

run_script() {
    local fixture_dir="$1"
    shift
    env \
        PATH="$fixture_dir/bin:$PATH" \
        CALL_LOG="$fixture_dir/calls.log" \
        DOKPLOY_URL="https://dokploy.example.test" \
        DOKPLOY_API_KEY="dokploy-key-canary" \
        DOKPLOY_APPLICATION_ID="app-1" \
        DOKPLOY_REGISTRY_ID="reg-1" \
        IMAGE_REFERENCE="registry.example.test/java-chat/java-chat@sha256:${TEST_DIGEST}" \
        SOURCE_COMMIT="${TEST_COMMIT}" \
        PUBLIC_URL="${TEST_PUBLIC_URL:-https://dev.example.test}" \
        bash scripts/deploy_dokploy_image.sh "$@" 2>&1
}

# 1. Private host routes both Dokploy API calls and the /actuator/info rollout probe over tailnet.
fixture="$(create_fixture private-host-probe delay1)"
output="$(run_script "$fixture" "ingress.example.ts.net")"
calls="$(cat "$fixture/calls.log")"
probe_line="$(grep '/actuator/info' "$fixture/calls.log" | tail -n 1)"
assert_contains "$calls" "--connect-to dokploy.example.test:443:ingress.example.ts.net:443 --noproxy *" "Dokploy calls connect through private host"
assert_contains "$probe_line" "curl --disable " "rollout probe keeps --disable as first curl option"
assert_contains "$probe_line" "--proto =https" "rollout probe restricts protocol to HTTPS"
assert_contains "$probe_line" "--connect-to dev.example.test:443:ingress.example.ts.net:443" "rollout probe connects through private host"
assert_contains "$probe_line" "--noproxy *" "rollout probe bypasses proxies on private host"
assert_contains "$probe_line" "https://dev.example.test/actuator/info" "rollout probe targets /actuator/info"
assert_contains "$output" "https://dev.example.test serves ${TEST_COMMIT}" "rollout waits for updated commit and reports success"

# 2. Explicit :443 and trailing slash normalize cleanly without duplicating :443 in --connect-to.
fixture="$(create_fixture explicit-port-443 immediate)"
output="$(TEST_PUBLIC_URL="https://dev.example.test:443/" run_script "$fixture" "ingress.example.ts.net")"
probe_line="$(grep '/actuator/info' "$fixture/calls.log" | tail -n 1)"
assert_contains "$probe_line" "--connect-to dev.example.test:443:ingress.example.ts.net:443" "explicit :443 extracts bare hostname for --connect-to"
assert_not_contains "$probe_line" ":443:443:" "explicit :443 does not duplicate port in --connect-to"
assert_contains "$probe_line" "https://dev.example.test:443/actuator/info" "trailing slash is stripped before /actuator/info"
assert_contains "$output" "https://dev.example.test:443 serves ${TEST_COMMIT}" "explicit :443 rollout reports success"

# 3. Omitting private host leaves both Dokploy and rollout probes unpinned and strips trailing slash.
fixture="$(create_fixture direct-probe immediate)"
output="$(TEST_PUBLIC_URL="https://prod.example.test/" run_script "$fixture")"
calls="$(cat "$fixture/calls.log")"
assert_not_contains "$calls" "--connect-to" "direct run omits --connect-to"
assert_contains "$calls" "https://prod.example.test/actuator/info" "trailing slash is normalized before /actuator/info"
assert_contains "$output" "https://prod.example.test serves ${TEST_COMMIT}" "direct rollout reports success"

# 4. Non-HTTPS, path-bearing, and non-443 PUBLIC_URL values fail closed before issuing any requests.
for invalid_url in \
    "http://dev.example.test" \
    "https://dev.example.test/prefix" \
    "https://dev.example.test:8443"; do
    fixture="$(create_fixture "invalid-$(printf '%s' "$invalid_url" | tr -c 'a-zA-Z0-9' '_')" immediate)"
    if output="$(TEST_PUBLIC_URL="$invalid_url" run_script "$fixture" "ingress.example.ts.net")"; then
        fail_test "invalid PUBLIC_URL must fail closed: $invalid_url"
    fi
    assert_contains "$output" "PUBLIC_URL must be the HTTPS origin on port 443." "invalid PUBLIC_URL reports clear error ($invalid_url)"
    if [[ -s "$fixture/calls.log" ]]; then
        fail_test "invalid PUBLIC_URL must not issue any curl requests ($invalid_url)"
    fi
done

# 5. Persistent 403 surfaces the last HTTP status instead of failing silently.
fixture="$(create_fixture forbidden-probe forbidden)"
if output="$(run_script "$fixture" "ingress.example.ts.net")"; then
    fail_test "persistent HTTP 403 must fail rollout verification"
fi
assert_contains "$output" "last probe: HTTP 403" "rollout failure surfaces last HTTP status"

printf 'PASS: deploy_dokploy_image.sh validates PUBLIC_URL, routes rollout probes through private_host, and reports probe errors.\n'
