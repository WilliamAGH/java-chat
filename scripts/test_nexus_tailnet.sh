#!/usr/bin/env bash

set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

PEER_STATUS_JSON='{"Peer":{"nodekey1":{"HostName":"ingress-node","DNSName":"ingress-node.example.test.","TailscaleIPs":["100.64.9.9","fd7a::9"]}}}'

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

# macOS enforces a 104-byte AF_UNIX path ceiling; keep the temp directory short under /tmp.
WORK_ROOT="$(mktemp -d /tmp/nt.XXXXXX)"
cleanup() {
    rm -rf "$WORK_ROOT"
}
trap cleanup EXIT

create_fixture() {
    local fixture_name="$1"
    local challenge_headers="${2:-HTTP/2 401\r\ndocker-distribution-api-version: registry/2.0\r\n}"
    local ui_status="${3:-404}"
    local fixture_dir="$WORK_ROOT/$fixture_name"
    local stub_bin="$fixture_dir/bin"
    local call_log="$fixture_dir/calls.log"
    local socket_path="$fixture_dir/ts.sock"

    mkdir -p "$stub_bin"
    : >"$call_log"

    python3 -c 'import socket, sys; sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); sock.bind(sys.argv[1])' "$socket_path"
    if [[ ! -S "$socket_path" ]]; then
        fail_test "failed to create stub tailscaled socket at $socket_path"
    fi

    cat >"$stub_bin/sudo" <<'EOF'
#!/usr/bin/env bash
set -u
[ "${1:-}" = "-n" ] && shift
exec "$@"
EOF

    cat >"$stub_bin/tailscale" <<'EOF'
#!/usr/bin/env bash
set -u
printf 'tailscale %s\n' "$*" >> "$CALL_LOG"
case "$*" in
  *"status --json"*) printf '%s' "$PEER_STATUS" ;;
esac
EOF

    cat >"$stub_bin/tailscaled" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF

    cat >"$stub_bin/timeout" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF

    cat >"$stub_bin/sleep" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF

    cat >"$stub_bin/iptables" <<'EOF'
#!/usr/bin/env bash
set -u
printf 'iptables %s\n' "$*" >> "$CALL_LOG"
case "$*" in
  *"-L NEXUS_TAILNET"*) printf 'pkts bytes target\n   12   3000 DNAT\n' ;;
esac
RULE_STATE="$CALL_LOG.masquerade"
RULE='-A POSTROUTING -d 100.64.9.9/32 -o tailscale0 -p tcp -m tcp --dport 8443 -j MASQUERADE'
case "$*" in
  *"-I POSTROUTING 1 -o tailscale0 -d 100.64.9.9"*) printf '%s\n' "$RULE" > "$RULE_STATE" ;;
  *"-S POSTROUTING"*)
    [ -f "$CALL_LOG.list-fails" ] && exit 4
    [ -f "$RULE_STATE" ] && cat "$RULE_STATE" ;;
  *"-D POSTROUTING"*)
    [ -f "$CALL_LOG.delete-refused" ] && exit 1
    if [ -f "$RULE_STATE" ] && [ "-t nat ${RULE/#-A/-D}" = "$*" ]; then
      rm "$RULE_STATE"
      exit 0
    fi
    exit 1 ;;
esac
exit 0
EOF

    cat >"$stub_bin/ip6tables" <<'EOF'
#!/usr/bin/env bash
printf 'ip6tables %s\n' "$*" >> "$CALL_LOG"
EOF

    cat >"$stub_bin/tee" <<'EOF'
#!/usr/bin/env bash
printf 'tee %s\n' "$*" >> "$CALL_LOG"
cat >> "$CALL_LOG.hosts"
EOF

    cat >"$stub_bin/sed" <<'EOF'
#!/usr/bin/env bash
printf 'sed %s\n' "$*" >> "$CALL_LOG"
EOF

    cat >"$stub_bin/curl" <<EOF
#!/usr/bin/env bash
set -u
printf 'curl %s\n' "\$*" >> "\$CALL_LOG"
case "\$*" in
  *--config*) cat >> "\$CALL_LOG.stdin"; printf '{"value":"jwt-canary"}' ;;
  *--dump-header*) printf '${challenge_headers}' ;;
  *) printf '${ui_status}' ;;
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
        RUNNER_TEMP="$fixture_dir" \
        CALL_LOG="$fixture_dir/calls.log" \
        PEER_STATUS="${TEST_PEER_STATUS:-$PEER_STATUS_JSON}" \
        NEXUS_TAILNET_SOCKET="$fixture_dir/ts.sock" \
        ACTIONS_ID_TOKEN_REQUEST_URL="https://token.example/oidc?api-version=2" \
        ACTIONS_ID_TOKEN_REQUEST_TOKEN="request-bearer-canary" \
        GITHUB_RUN_ID="42" \
        GITHUB_JOB="${TEST_GITHUB_JOB:-build}" \
        RUNNER_ARCH="${TEST_RUNNER_ARCH:-X64}" \
        NEXUS_TAILNET_CLIENT_ID="${TEST_CLIENT_ID:-}" \
        NEXUS_TAILNET_AUDIENCE="${TEST_AUDIENCE:-}" \
        NEXUS_TAILNET_TAGS="${TEST_TAGS:-}" \
        bash scripts/nexus-tailnet.sh "$@" 2>&1
}

# 1. Join passes token via file, masks JWT, sanitizes hostname, and removes token file.
fixture="$(create_fixture join-success)"
output="$(
    TEST_CLIENT_ID="client-id-value" \
    TEST_AUDIENCE="api.example/audience" \
    TEST_TAGS="tag:ci-registry" \
    TEST_GITHUB_JOB="publish_and_deploy" \
    TEST_RUNNER_ARCH="X64" \
    run_script "$fixture" join
)"
calls="$(cat "$fixture/calls.log")"
stdin_capture="$(cat "$fixture/calls.log.stdin")"
assert_contains "$calls" "--client-id=client-id-value?ephemeral=true&preauthorized=true" "join passes ephemeral client id"
assert_contains "$calls" "--id-token=file:$fixture/nexus-tailnet-id-token" "join passes token via file"
assert_contains "$calls" "--advertise-tags=tag:ci-registry" "join advertises registry tag"
assert_contains "$calls" "--accept-dns=false" "join disables tailnet DNS"
assert_contains "$calls" "--hostname=gh-42-publish-and-deploy-x64" "join sanitizes hostname"
assert_not_contains "$calls" "jwt-canary" "join keeps JWT out of command arguments"
assert_not_contains "$calls" "request-bearer-canary" "join keeps bearer token out of command arguments"
assert_contains "$output" "::add-mask::jwt-canary" "join masks OIDC token"
assert_contains "$stdin_capture" "audience=api.example%2Faudience" "join URL-encodes audience"
assert_contains "$stdin_capture" "Authorization: bearer request-bearer-canary" "join sends bearer on curl stdin"
if [[ -e "$fixture/nexus-tailnet-id-token" ]]; then
    fail_test "join must delete the temporary OIDC token file after use"
fi

# 2. Join fails closed when trust credentials are absent.
fixture="$(create_fixture join-missing-credentials)"
if output="$(TEST_TAGS="tag:ci-registry" run_script "$fixture" join)"; then
    fail_test "join without credentials must fail"
fi
assert_contains "$output" "no tailnet trust credential" "missing credentials reports clear error"
assert_not_contains "$(cat "$fixture/calls.log")" "tailscale up" "missing credentials skips tailscale up"

# 3. Redirect maps synthetic IPs, strips registry namespaces, and verifies challenge.
fixture="$(create_fixture redirect-success)"
output="$(run_script "$fixture" redirect ingress-node registry.example.test mirror.example.test/library)"
calls="$(cat "$fixture/calls.log")"
hosts_capture="$(cat "$fixture/calls.log.hosts")"
assert_contains "$calls" "-t nat -A NEXUS_TAILNET -d 198.18.0.1 -p tcp --dport 443 -j DNAT --to-destination 100.64.9.9:8443" "redirect installs first synthetic DNAT rule"
assert_contains "$calls" "-t nat -A NEXUS_TAILNET -d 198.18.0.2 -p tcp --dport 443 -j DNAT --to-destination 100.64.9.9:8443" "redirect installs second synthetic DNAT rule"
assert_contains "$calls" "-t nat -I OUTPUT 1 -j NEXUS_TAILNET" "redirect hooks OUTPUT"
assert_contains "$calls" "-t nat -I PREROUTING 1 -j NEXUS_TAILNET" "redirect hooks PREROUTING"
assert_contains "$calls" "-t mangle -I POSTROUTING 1 -o tailscale0" "redirect clamps TCP MSS"
assert_contains "$calls" "https://mirror.example.test/v2/" "redirect probes stripped registry hostname"
assert_not_contains "$calls" "/library" "redirect strips namespace before probing"
assert_not_contains "$calls" "ip6tables" "redirect avoids ip6tables rules"
expected_hosts=$'198.18.0.1 registry.example.test # nexus-tailnet\n198.18.0.2 mirror.example.test # nexus-tailnet'
if [[ "$hosts_capture" != "$expected_hosts" ]]; then
    fail_test "unexpected hosts file entries: $hosts_capture"
fi

# 4. Redirect fails closed when peer is absent, registry rejects challenge, or UI answers 200.
fixture="$(create_fixture redirect-missing-peer)"
if output="$(TEST_PEER_STATUS='{"Peer":{}}' run_script "$fixture" redirect missing-node registry.example.test)"; then
    fail_test "redirect with missing peer must fail"
fi
assert_contains "$output" "shows no peer named missing-node" "missing peer reports clear error"
assert_not_contains "$(cat "$fixture/calls.log")" "DNAT" "missing peer installs no DNAT rules"

fixture="$(create_fixture redirect-no-challenge 'HTTP/2 403\r\n' '404')"
if output="$(run_script "$fixture" redirect ingress-node registry.example.test)"; then
    fail_test "redirect without 401 challenge must fail"
fi
assert_contains "$output" "did not answer its registry challenge" "403 challenge failure reports clear error"

fixture="$(create_fixture redirect-ui-exposed 'HTTP/2 401\r\ndocker-distribution-api-version: registry/2.0\r\n' '200')"
if output="$(run_script "$fixture" redirect ingress-node registry.example.test)"; then
    fail_test "redirect when root path answers 200 must fail"
fi
assert_contains "$output" "served a page outside /v2" "exposed UI reports clear error"

# 5. Leave removes redirect rules, host entries, and masquerade rule, and is idempotent.
fixture="$(create_fixture leave-success)"
run_script "$fixture" redirect ingress-node registry.example.test >/dev/null
run_script "$fixture" leave >/dev/null
calls="$(cat "$fixture/calls.log")"
assert_contains "$calls" "sed -i /# nexus-tailnet\$/d /etc/hosts" "leave removes hosts entries"
assert_contains "$calls" "-t nat -X NEXUS_TAILNET" "leave deletes chain"
assert_contains "$calls" "-t nat -D POSTROUTING -d 100.64.9.9/32 -o tailscale0 -p tcp -m tcp --dport 8443 -j MASQUERADE" "leave deletes exact masquerade rule"
if [[ -e "$fixture/calls.log.masquerade" ]]; then
    fail_test "leave must remove the installed masquerade rule"
fi
run_script "$fixture" leave >/dev/null

# 6. Leave fails loudly when masquerade cleanup or listing fails, while still logging out.
fixture="$(create_fixture leave-delete-refused)"
run_script "$fixture" redirect ingress-node registry.example.test >/dev/null
: >"$fixture/calls.log.delete-refused"
if output="$(run_script "$fixture" leave)"; then
    fail_test "leave must fail when masquerade deletion is refused"
fi
assert_contains "$output" "could not delete the installed masquerade rule" "refused delete reports clear error"
assert_not_contains "$output" "removed the registry redirect" "refused delete does not claim success"

fixture="$(create_fixture leave-list-fails)"
run_script "$fixture" redirect ingress-node registry.example.test >/dev/null
: >"$fixture/calls.log.list-fails"
if output="$(run_script "$fixture" leave)"; then
    fail_test "leave must fail when POSTROUTING listing fails"
fi
assert_contains "$output" "could not list the POSTROUTING rules" "listing failure reports clear error"
assert_contains "$(cat "$fixture/calls.log")" "logout" "listing failure still logs out of tailscale"

printf 'PASS: nexus-tailnet.sh enforces OIDC file auth, synthetic redirects, fail-closed probes, and cleanup.\n'
