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
trap cleanup EXIT

TEST_DIGEST="$(printf 'a%.0s' {1..64})"
TEST_COMMIT="7e858a3c8084ec4fbb98c8fe668ffd808c2a1d66"
TEST_OLD_COMMIT="1111111111111111111111111111111111111111"

create_fixture() {
    local fixture_name="$1"
    local probe_delay_count="${2:-0}"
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
    if (( count <= ${probe_delay_count} )); then
      printf '{"deployment":{"commit":"${TEST_OLD_COMMIT}"}}'
    else
      printf '{"deployment":{"commit":"${TEST_COMMIT}"}}'
    fi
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
fixture="$(create_fixture private-host-probe 1)"
output="$(run_script "$fixture" "ingress.example.ts.net")"
calls="$(cat "$fixture/calls.log")"
assert_contains "$calls" "--connect-to dokploy.example.test:443:ingress.example.ts.net:443 --noproxy *" "Dokploy calls connect through private host"
assert_contains "$calls" "--proto =https --connect-to dev.example.test:443:ingress.example.ts.net:443 --noproxy * https://dev.example.test/actuator/info" "rollout probe connects through private host"
assert_contains "$output" "https://dev.example.test serves ${TEST_COMMIT}" "rollout waits for updated commit and reports success"

# 2. Omitting private host leaves both Dokploy and rollout probes unpinned and strips trailing slash.
fixture="$(create_fixture direct-probe 0)"
output="$(TEST_PUBLIC_URL="https://prod.example.test/" run_script "$fixture")"
calls="$(cat "$fixture/calls.log")"
assert_not_contains "$calls" "--connect-to" "direct run omits --connect-to"
assert_contains "$calls" "https://prod.example.test/actuator/info" "trailing slash is normalized before /actuator/info"
assert_contains "$output" "https://prod.example.test serves ${TEST_COMMIT}" "direct rollout reports success"

# 3. Non-HTTPS or path-bearing PUBLIC_URL fails closed before issuing any requests.
fixture="$(create_fixture invalid-public-url 0)"
if output="$(TEST_PUBLIC_URL="http://dev.example.test" run_script "$fixture" "ingress.example.ts.net")"; then
    fail_test "http PUBLIC_URL must fail closed"
fi
assert_contains "$output" "PUBLIC_URL must be the HTTPS origin on port 443." "invalid PUBLIC_URL reports clear error"
if [[ -s "$fixture/calls.log" ]]; then
    fail_test "invalid PUBLIC_URL must not issue any curl requests"
fi

printf 'PASS: deploy_dokploy_image.sh validates PUBLIC_URL and routes rollout probes through private_host when set.\n'
