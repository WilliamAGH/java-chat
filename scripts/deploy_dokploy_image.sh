#!/usr/bin/env bash
# Points the environment's Dokploy application at one published image digest,
# deploys it, and waits until the public endpoint serves the deployed commit.
# CI runs this after publishing the multi-platform image [DP1b].
set -euo pipefail

: "${DOKPLOY_URL:?}" "${DOKPLOY_API_KEY:?}" "${DOKPLOY_APPLICATION_ID:?}"
: "${DOKPLOY_REGISTRY_ID:?}" "${IMAGE_REFERENCE:?}" "${SOURCE_COMMIT:?}" "${PUBLIC_URL:?}"

if [[ ! "$IMAGE_REFERENCE" =~ @sha256:([a-f0-9]{64})$ ]]; then
  printf 'IMAGE_REFERENCE must end in an exact @sha256 digest: %s\n' "$IMAGE_REFERENCE" >&2
  exit 1
fi
image_digest="${BASH_REMATCH[1]}"
if [[ ! "$DOKPLOY_URL" =~ ^https://([a-zA-Z0-9.-]+)(:443)?/?$ ]]; then
  printf 'DOKPLOY_URL must be the HTTPS origin on port 443.\n' >&2
  exit 1
fi
dokploy_host="${BASH_REMATCH[1]}"
dokploy_api="${DOKPLOY_URL%/}/api"
if [[ ! "$PUBLIC_URL" =~ ^https://([a-zA-Z0-9.-]+)(:443)?/?$ ]]; then
  printf 'PUBLIC_URL must be the HTTPS origin on port 443.\n' >&2
  exit 1
fi
public_host="${BASH_REMATCH[1]}"
public_origin="${PUBLIC_URL%/}"
private_host="${1:-}"
if [[ -n "$private_host" && ! "$private_host" =~ ^[a-zA-Z0-9.-]+\.ts\.net$ ]]; then
  printf 'The private Dokploy host must be a Tailscale DNS name.\n' >&2
  exit 1
fi
# Dokploy resolves its ${DOKPLOY_SOURCE_REVISION} label placeholder only for Git
# sources, so an image deployment carries the commit in the label itself.
revision_label="otel.service.version"

dokploy_request() {
  local method="$1"
  local endpoint="$2"
  local dokploy_request_json="${3:-}"
  local response_file
  local http_status
  response_file="$(mktemp)"
  local curl_args=(
    --silent --show-error --connect-timeout 10 --max-time 30
    --proto '=https' --header @-
    --output "$response_file" --write-out '%{http_code}'
    "${dokploy_api}/${endpoint}"
  )
  # Keep the existing TLS identity while reaching only the private Dokploy origin.
  if [[ -n "$private_host" ]]; then
    curl_args+=(--connect-to "${dokploy_host}:443:${private_host}:443" --noproxy '*')
  fi
  if [[ "$method" == POST ]]; then
    curl_args+=(--header 'content-type: application/json' --data "$dokploy_request_json")
  fi
  if ! http_status="$(curl --disable "${curl_args[@]}" <<<"x-api-key: ${DOKPLOY_API_KEY}")"; then
    rm -f "$response_file"
    return 1
  fi
  if [[ ! "$http_status" =~ ^2[0-9]{2}$ ]] || ! jq empty "$response_file" >/dev/null 2>&1; then
    printf 'Dokploy %s %s returned HTTP %s (expected 2xx JSON; check Cloudflare Access / allowlist)\n' \
      "$method" "$endpoint" "${http_status:-unknown}" >&2
    rm -f "$response_file"
    return 1
  fi
  cat "$response_file"
  rm -f "$response_file"
}

dokploy_get() {
  dokploy_request GET "$1"
}

dokploy_post() {
  dokploy_request POST "$1" "$2"
}

application="$(dokploy_get "application.one?applicationId=${DOKPLOY_APPLICATION_ID}")"
# A release must not change the application's source or pull credentials.
if ! jq --exit-status --arg applicationId "$DOKPLOY_APPLICATION_ID" --arg registryId "$DOKPLOY_REGISTRY_ID" \
  '.applicationId == $applicationId and .sourceType == "docker" and .registryId == $registryId
   and (.dockerImage | type == "string" and length > 0)
   and (.username // "") == "" and (.password // "") == "" and (.registryUrl // "") == ""' \
  <<<"$application" >/dev/null; then
  printf 'Dokploy did not return the expected Docker application and pull registry; no changes made.\n' >&2
  exit 1
fi
current_labels="$(jq --compact-output '.labelsSwarm // {}' <<<"$application")"
target_labels="$(jq --compact-output --arg key "$revision_label" --arg commit "$SOURCE_COMMIT" \
  '.[$key] = $commit' <<<"$current_labels")"
update_request="$(jq --null-input --compact-output \
  --arg applicationId "$DOKPLOY_APPLICATION_ID" --arg dockerImage "$IMAGE_REFERENCE" \
  --arg expectedDockerImage "$(jq --raw-output .dockerImage <<<"$application")" \
  --argjson expectedLabelsSwarm "$current_labels" --argjson labelsSwarm "$target_labels" \
  '{applicationId: $applicationId, expectedDockerImage: $expectedDockerImage,
    expectedLabelsSwarm: $expectedLabelsSwarm, dockerImage: $dockerImage, labelsSwarm: $labelsSwarm}')"
dokploy_post application.update "$update_request" >/dev/null

deploy_request="$(jq --null-input --compact-output \
  --arg applicationId "$DOKPLOY_APPLICATION_ID" --arg expectedDockerImage "$IMAGE_REFERENCE" \
  --argjson expectedLabelsSwarm "$target_labels" --arg idempotencyKey "$image_digest" \
  --arg title "CI deploy ${SOURCE_COMMIT:0:12}" \
  '{applicationId: $applicationId, expectedDockerImage: $expectedDockerImage,
    expectedLabelsSwarm: $expectedLabelsSwarm, idempotencyKey: $idempotencyKey, title: $title}')"
deployment_id="$(dokploy_post application.deploy "$deploy_request" \
  | jq --exit-status --raw-output '.deploymentId | strings | select(length > 0)')"
printf 'Submitted Dokploy deployment %s for %s\n' "$deployment_id" "$IMAGE_REFERENCE"

# Each poll spends one request from the deploy key's daily Dokploy quota; at 5 s the
# polls alone exhausted a 1000-request key in about a day of development deploys.
deployment_status=""
for _ in $(seq 1 30); do
  deployment_status="$(dokploy_get "deployment.all?applicationId=${DOKPLOY_APPLICATION_ID}" \
    | jq --raw-output --arg id "$deployment_id" '.[] | select(.deploymentId == $id) | .status')"
  [[ "$deployment_status" == "done" || "$deployment_status" == "error" ]] && break
  sleep 20
done
if [[ "$deployment_status" != "done" ]]; then
  printf 'Dokploy deployment %s ended as %s\n' "$deployment_id" "${deployment_status:-missing}" >&2
  exit 1
fi

# Dokploy records `done` once Swarm accepts the update; the rollout is proven
# only when the endpoint reports the deployed commit. Route the probe through
# the private ingress host when provided so tailnet-gated environments verify
# over the same network the deployment runner already joined.
probe_curl_args=(
  --silent --show-error --connect-timeout 5 --max-time 15
  --proto '=https' --write-out '%{http_code}'
)
if [[ -n "$private_host" ]]; then
  probe_curl_args+=(--connect-to "${public_host}:443:${private_host}:443" --noproxy '*')
fi
served_commit=""
last_probe_detail="no response"
probe_deadline=$((SECONDS + 900))
for _ in $(seq 1 90); do
  probe_body="$(mktemp)"
  probe_error="$(mktemp)"
  if probe_http_status="$(curl --disable "${probe_curl_args[@]}" \
    --output "$probe_body" "${public_origin}/actuator/info" 2>"$probe_error")"; then
    served_commit="$(jq --raw-output '.deployment.commit // empty' "$probe_body" 2>/dev/null || true)"
    last_probe_detail="HTTP ${probe_http_status:-unknown}"
  else
    served_commit=""
    probe_error_text="$(tr '\n' ' ' <"$probe_error" | sed 's/[[:space:]]\+/ /g; s/^ //; s/ $//')"
    last_probe_detail="curl error: ${probe_error_text:-unknown}"
  fi
  rm -f "$probe_body" "$probe_error"
  if [[ "$served_commit" == "$SOURCE_COMMIT" ]]; then
    printf '%s serves %s from %s\n' "$public_origin" "$SOURCE_COMMIT" "$IMAGE_REFERENCE"
    exit 0
  fi
  if (( SECONDS >= probe_deadline )); then
    break
  fi
  sleep 10
done
printf '%s still serves %s (last probe: %s), expected %s\n' \
  "$public_origin" "${served_commit:-nothing}" "$last_probe_detail" "$SOURCE_COMMIT" >&2
exit 1
