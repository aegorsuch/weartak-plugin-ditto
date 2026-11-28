#!/bin/sh
set +x
set -eu
umask 077

unset WEARTAK_RELEASE_KEYSTORE_B64 RELEASE_STORE_PASSWORD RELEASE_KEY_ALIAS RELEASE_KEY_PASSWORD DITTO_COMMUNITY_IDENTITY
ROOT="${CI_PROJECT_DIR:?}"
cd "$ROOT"
ORIGINAL="$(mktemp)"
LOG="$(mktemp)"
cp ci/plugin-sdk.json "$ORIGINAL"
trap 'cp "$ORIGINAL" ci/plugin-sdk.json; rm -f "$ORIGINAL" "$LOG"' EXIT

jq '.commit = "7d01155f51a2e00835406dd4ee3f68ef6cd49c22" |
    .tree = "a1b9a099700b00667d471a5e8a256b3fe242b294" |
    .release_sha256.linux = ("0" * 64)' "$ORIGINAL" > ci/plugin-sdk.json

set +e
sh ci/prepare_pinned_plugin_sdk.sh >"$LOG" 2>&1
RESULT=$?
set -e

if [ "$RESULT" -eq 0 ] ||
    ! grep -q '^BUILD SUCCESSFUL' "$LOG" ||
    ! grep -q '^build/outputs/aar/weartak-plugin-sdk-release.aar: FAILED$' "$LOG" ||
    ! grep -q '^sha256sum: WARNING: 1 computed checksum did NOT match$' "$LOG"; then
    echo "SDK candidate qualification failed before the expected checksum mismatch" >&2
    exit 1
fi

HASH="$(sed -n 's/^\([0-9a-f]\{64\}\)  build\/outputs\/aar\/weartak-plugin-sdk-release\.aar$/\1/p' "$LOG")"
if [ "$(printf '%s\n' "$HASH" | wc -l)" -ne 1 ] ||
    [ "${#HASH}" -ne 64 ] ||
    [ "$HASH" = "$(printf '%064d' 0)" ]; then
    echo "SDK candidate checksum missing or ambiguous" >&2
    exit 1
fi
printf 'Candidate SDK commit: %s\n' 7d01155f51a2e00835406dd4ee3f68ef6cd49c22
printf 'Candidate SDK tree: %s\n' a1b9a099700b00667d471a5e8a256b3fe242b294
printf 'Pinned core builder: %s\n' 86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3
printf 'Pinned core builder tree: %s\n' b73301802e4031ffe5fcae7429775e77a295bb5b
printf 'Overlay source SHA-256: %s\n' "$(jq -er .overlay.source_sha256 "$ORIGINAL")"
printf 'Overlay archive SHA-256: %s\n' "$(jq -er .overlay.archive_sha256 "$ORIGINAL")"
printf 'Runner: %s/%s\n' "$(uname -s)" "$(uname -m)"
printf 'Candidate combined SDK Linux SHA-256: %s\n' "$HASH"
