#!/usr/bin/env bash
# Reach the private container registries from a GitHub-hosted runner over the tailnet.
#
# The registries refuse the runners' public addresses, so a Deploy job that logs in or pulls from them gets
# HTTP 403. A job joins the tailnet as an ephemeral node with a GitHub OIDC token (workload identity
# federation, no stored credential), then sends HTTPS for the named registry hosts, and only those names, to a
# registry-only listener on one tailnet peer. Names, certificates and logins do not change.
#
# Every Nexus name shares one public address, so redirecting that address would also strand a co-hosted name
# such as the Nexus web UI. Each registry name instead maps in the runner's hosts file to its own address from
# a range no real host uses, and only that address is redirected. The runner, the Docker daemon and a BuildKit
# container on the host network (docker/setup-buildx-action driver-opts: network=host) read the hosts file;
# every other name keeps its normal route.
#
# Usage, on a GitHub-hosted runner with `id-token: write`:
#   nexus-tailnet.sh join                          needs NEXUS_TAILNET_CLIENT_ID, NEXUS_TAILNET_AUDIENCE, NEXUS_TAILNET_TAGS
#   nexus-tailnet.sh redirect <peer> <host>...     peer is the tailnet host name of the listener
#   nexus-tailnet.sh leave                         remove the redirect and leave the tailnet; safe to repeat
set -euo pipefail

TAILSCALE_VERSION=1.106.4
TAILSCALE_SHA256_AMD64=b2ed0c7b6109669d690ceef57e9112a0fc24f45c5cafacdc2ae999a91d1050f1
TAILSCALE_SHA256_ARM64=60f9338104b1fef6cb1a9bfc2343ada46af245f31ec725851df267b8fa4d987d
PORT=8443
CHAIN=NEXUS_TAILNET
SOCKET=${NEXUS_TAILNET_SOCKET:-/var/run/tailscale/tailscaled.sock}
TEMP=${RUNNER_TEMP:-/tmp}
HOSTS_FILE=/etc/hosts
HOSTS_MARK="# nexus-tailnet"
# RFC 2544 benchmarking addresses (198.18.0.0/15): never assigned to a real host or a GitHub-hosted runner network.
SYNTHETIC_PREFIX=198.18.0

die() {
  echo "::error::nexus-tailnet: $*" >&2
  exit 1
}

ts() { sudo -n tailscale --socket="$SOCKET" "$@"; }

install_tailscale() {
  local arch sha archive
  case "$(uname -m)" in
    x86_64) arch=amd64 sha=$TAILSCALE_SHA256_AMD64 ;;
    aarch64) arch=arm64 sha=$TAILSCALE_SHA256_ARM64 ;;
    *) die "unsupported architecture $(uname -m)" ;;
  esac
  archive="$TEMP/tailscale_${TAILSCALE_VERSION}_${arch}.tgz"
  curl --fail --silent --show-error --location --connect-timeout 10 --max-time 120 \
    "https://pkgs.tailscale.com/stable/tailscale_${TAILSCALE_VERSION}_${arch}.tgz" --output "$archive"
  echo "$sha  $archive" | sha256sum --check --quiet || die "tailscale archive checksum mismatch"
  tar --extract --gzip --file "$archive" --directory "$TEMP"
  sudo -n install -m 0755 "$TEMP/tailscale_${TAILSCALE_VERSION}_${arch}/tailscale" "$TEMP/tailscale_${TAILSCALE_VERSION}_${arch}/tailscaled" /usr/local/bin/
}

# Writes the OIDC token to a 0600 file named by the first argument. The bearer that authorizes the request
# and the token itself reach curl and tailscale through stdin and a file, never process arguments.
fetch_id_token() {
  local file=$1 audience response token
  : "${ACTIONS_ID_TOKEN_REQUEST_URL:?the job needs id-token: write}" "${ACTIONS_ID_TOKEN_REQUEST_TOKEN:?the job needs id-token: write}"
  audience=$(jq -nr --arg a "$NEXUS_TAILNET_AUDIENCE" '$a | @uri')
  response=$(curl --fail --silent --show-error --connect-timeout 10 --max-time 30 --config - <<EOF
url = "${ACTIONS_ID_TOKEN_REQUEST_URL}&audience=${audience}"
header = "Authorization: bearer ${ACTIONS_ID_TOKEN_REQUEST_TOKEN}"
EOF
  ) || die "GitHub did not issue an OIDC token"
  token=$(jq -er '.value' <<<"$response") || die "GitHub's OIDC response held no token"
  echo "::add-mask::$token"
  (umask 077 && printf '%s' "$token" >"$file")
}

join() {
  [ -n "${NEXUS_TAILNET_CLIENT_ID:-}" ] && [ -n "${NEXUS_TAILNET_AUDIENCE:-}" ] && [ -n "${NEXUS_TAILNET_TAGS:-}" ] ||
    die "this environment has no tailnet trust credential for this event (NEXUS_TAILNET_CLIENT_ID_<EVENT> and NEXUS_TAILNET_AUDIENCE_<EVENT> variables)"
  local token_file="$TEMP/nexus-tailnet-id-token" waited=0
  command -v tailscaled >/dev/null || install_tailscale
  sudo -n mkdir -p "$(dirname "$SOCKET")"
  sudo -n sh -c "nohup tailscaled --state=mem: --socket=$SOCKET >$TEMP/tailscaled.log 2>&1 &"
  until [ -S "$SOCKET" ]; do
    waited=$((waited + 1))
    [ "$waited" -le 30 ] || die "tailscaled did not start: $(tail -n 5 "$TEMP/tailscaled.log")"
    sleep 1
  done
  fetch_id_token "$token_file"
  # A node name must be one DNS label: lowercase letters, digits and hyphens, at most 63 characters.
  # Job ids such as publish_and_deploy contain underscores, which tailscale up refuses.
  local hostname
  hostname=$(printf 'gh-%s-%s-%s' "${GITHUB_RUN_ID:-0}" "${GITHUB_JOB:-job}" "${RUNNER_ARCH:-x}" |
    tr '[:upper:]' '[:lower:]' | tr -c 'a-z0-9-' '-')
  hostname=${hostname:0:63}
  while [ "${hostname%-}" != "$hostname" ]; do hostname=${hostname%-}; done
  # The audience binds the token to this identity; it is not a one-time credential, so the file is removed once used.
  ts up --client-id="${NEXUS_TAILNET_CLIENT_ID}?ephemeral=true&preauthorized=true" --id-token="file:$token_file" \
    --advertise-tags="$NEXUS_TAILNET_TAGS" --accept-dns=false --accept-routes=false --shields-up \
    --hostname="$hostname" --timeout=60s || {
    rm -f "$token_file"
    die "joining the tailnet failed"
  }
  rm -f "$token_file"
  echo "Joined the tailnet as an ephemeral node"
}

peer_address() {
  local peer=$1 address
  address=$(ts status --json | jq -r --arg peer "$peer" '
    [.Peer[]? | select(.HostName == $peer or ((.DNSName // "") | startswith($peer + ".")))][0].TailscaleIPs // []
    | map(select(test("^[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+$")))[0] // empty')
  [ -n "$address" ] || return 1
  printf '%s' "$address"
}

forget_names() { sudo -n sed -i "/${HOSTS_MARK}\$/d" "$HOSTS_FILE"; }

redirect() {
  local peer=${1:?peer} target host waited=0 ip index
  shift
  [ "$#" -gt 0 ] || die "no registry host given"
  # A registry value may carry a namespace (mirror.example/library); only its host name is resolved and probed.
  local -a names=()
  for host in "$@"; do names+=("${host%%/*}"); done
  set -- "${names[@]}"
  until target=$(peer_address "$peer"); do
    waited=$((waited + 1))
    [ "$waited" -le 30 ] || die "the tailnet shows no peer named $peer; its grant or tag is missing"
    sleep 1
  done
  timeout 10 bash -c "exec 3<>/dev/tcp/$target/$PORT" || die "the registry listener is unreachable over the tailnet"
  sudo -n iptables -t nat -N "$CHAIN" 2>/dev/null || sudo -n iptables -t nat -F "$CHAIN"
  forget_names
  index=0
  for host in "$@"; do
    index=$((index + 1))
    ip=$SYNTHETIC_PREFIX.$index
    sudo -n iptables -t nat -A "$CHAIN" -d "$ip" -p tcp --dport 443 -j DNAT --to-destination "$target:$PORT"
    # A hosts entry without an IPv6 address makes the name resolve to the redirected IPv4 address alone.
    printf '%s %s %s\n' "$ip" "$host" "$HOSTS_MARK" | sudo -n tee -a "$HOSTS_FILE" >/dev/null
  done
  sudo -n iptables -t nat -I OUTPUT 1 -j "$CHAIN"
  sudo -n iptables -t nat -I PREROUTING 1 -j "$CHAIN"
  # Packets keep the address they were routed from before the rewrite; only the tailnet address is routable to the peer.
  sudo -n iptables -t nat -I POSTROUTING 1 -o tailscale0 -d "$target" -p tcp --dport "$PORT" -j MASQUERADE
  # tailscale0 carries 1280-byte packets, and image layers fill every segment.
  sudo -n iptables -t mangle -I POSTROUTING 1 -o tailscale0 -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
  verify "$@"
}

# Each registry must answer its challenge through the redirect, and a path outside /v2 must not be served.
verify() {
  local host headers ui_status packets
  for host in "$@"; do
    headers=$(curl --silent --show-error --max-time 20 --dump-header - --output /dev/null "https://$host/v2/") ||
      die "$host did not answer over the redirect"
    grep -qi '^HTTP/[0-9.]* 401' <<<"$headers" || die "$host did not answer its registry challenge with 401"
    grep -qi '^docker-distribution-api-version: registry/2.0' <<<"$headers" || die "$host did not answer as a Docker registry"
    ui_status=$(curl --silent --max-time 20 --output /dev/null --write-out '%{http_code}' "https://$host/") || ui_status=000
    case "$ui_status" in
      2*) die "$host served a page outside /v2 through the registry listener (HTTP $ui_status)" ;;
    esac
  done
  packets=$(sudo -n iptables -t nat -L "$CHAIN" -n -v -x | awk '$1 ~ /^[0-9]+$/ { total += $1 } END { print total + 0 }')
  [ "$packets" -gt 0 ] || die "the registry connections did not cross the redirect"
  echo "Registry connections reach the tailnet listener on port $PORT; other paths are refused"
}

# redirect() installs the masquerade rule with a destination match (-d <peer address>), and iptables deletes only
# a rule whose arguments all match. Read each installed rule back and delete exactly that rule, so cleanup does
# not depend on knowing the peer address and cannot report success while the rule remains.
forget_masquerade() {
  local listing rule
  local -a spec
  while :; do
    # List separately so a failed listing is an error, never an empty list that reports the rule as gone.
    listing=$(sudo -n iptables -t nat -S POSTROUTING) || {
      echo "could not list the POSTROUTING rules to remove the masquerade rule" >&2
      return 1
    }
    rule=$(grep -E -- "^-A POSTROUTING .*-o tailscale0 .*--dport $PORT .*-j MASQUERADE\$" <<<"$listing" | head -n 1) || true
    [ -n "$rule" ] || return 0
    read -r -a spec <<<"${rule/#-A/-D}"
    sudo -n iptables -t nat "${spec[@]}" || {
      echo "could not delete the installed masquerade rule: $rule" >&2
      return 1
    }
  done
}

leave() {
  local status=0
  sudo -n iptables -t nat -D OUTPUT -j "$CHAIN" 2>/dev/null || true
  sudo -n iptables -t nat -D PREROUTING -j "$CHAIN" 2>/dev/null || true
  sudo -n iptables -t nat -F "$CHAIN" 2>/dev/null || true
  sudo -n iptables -t nat -X "$CHAIN" 2>/dev/null || true
  forget_names
  forget_masquerade || status=1
  sudo -n iptables -t mangle -D POSTROUTING -o tailscale0 -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true
  ts logout 2>/dev/null || true
  [ "$status" -eq 0 ] || return "$status"
  echo "Left the tailnet and removed the registry redirect"
}

case "${1:-}" in
  join) join ;;
  redirect) shift; redirect "$@" ;;
  leave) leave ;;
  *) echo "usage: $0 join | redirect <peer> <host>... | leave" >&2; exit 2 ;;
esac
