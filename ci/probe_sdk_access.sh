#!/bin/sh
set +x
set -eu
umask 077

SDK_URL='https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git'
SDK_COMMIT='35b294158c60ab455eb27ad7e69407efc6a6affc'
SDK_TREE='6b6f54f99266a1a172e3e0b04a8f74402cbf54a9'

if [ "${CI:-}" != true ] || [ "${CI_SERVER_HOST:-}" != git.tak.gov ] ||
    [ "${CI_PROJECT_ID:-}" != 6786 ] || [ -z "${CI_JOB_TOKEN:-}" ]; then
    echo 'Probe requires a Ditto project CI job token on git.tak.gov.' >&2
    exit 1
fi

unset token
token=$CI_JOB_TOKEN
unset CI_JOB_TOKEN
GIT_BIN=$(command -v git)
WORK_ROOT=$(mktemp -d)
trap 'unset token candidate; rm -rf "$WORK_ROOT"' EXIT
trap 'exit 1' HUP INT TERM
REPO="$WORK_ROOT/sdk.git"

clean_git() {
    env -i PATH=/usr/bin:/bin HOME="$WORK_ROOT" GIT_CONFIG_NOSYSTEM=1 \
        GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0 \
        "$GIT_BIN" -c core.hooksPath=/dev/null -c credential.helper= \
        -c http.extraHeader= -c http.followRedirects=false "$@"
}

if ! clean_git init --bare --quiet --template= "$REPO" >/dev/null 2>&1; then
    echo 'Probe initialization failed.' >&2
    exit 1
fi

fetch_with_token() {
    unset candidate
    candidate=$1
    shift
    printf '%s\n' "$candidate" | env -i PATH=/usr/bin:/bin HOME="$WORK_ROOT" \
        GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0 \
        sh -c '
            set -eu
            IFS= read -r token || exit 1
            encoded=$(printf "gitlab-ci-token:%s" "$token" | base64 | tr -d "\r\n")
            case "$encoded" in ""|*[!A-Za-z0-9+/=]*) exit 1 ;; esac
            GIT_CONFIG_COUNT=1
            GIT_CONFIG_KEY_0=http.https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/.extraHeader
            GIT_CONFIG_VALUE_0="Authorization: Basic $encoded"
            export GIT_CONFIG_COUNT GIT_CONFIG_KEY_0 GIT_CONFIG_VALUE_0
            unset token encoded
            actual=$("$1" config --get-urlmatch http.extraHeader \
                https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/info/refs) || exit 1
            [ "$actual" = "$GIT_CONFIG_VALUE_0" ] || exit 1
            unset actual
            exec "$@"
        ' sh "$GIT_BIN" -c core.hooksPath=/dev/null -c credential.helper= \
        -c http.followRedirects=false "$@"
}

if clean_git ls-remote --exit-code "$SDK_URL" HEAD >/dev/null 2>&1; then
    echo 'Clean unauthenticated SDK HEAD access succeeded.'
    if clean_git -C "$REPO" fetch --quiet --depth=1 --no-tags "$SDK_URL" "$SDK_COMMIT" >/dev/null 2>&1; then
        anon_commit=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{commit}' 2>/dev/null) || anon_commit=
        anon_tree=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{tree}' 2>/dev/null) || anon_tree=
        if [ "$anon_commit" = "$SDK_COMMIT" ] && [ "$anon_tree" = "$SDK_TREE" ]; then
            echo 'Clean unauthenticated SDK commit and tree verified.'
        else
            echo 'Clean unauthenticated SDK commit or tree verification failed.'
        fi
    else
        echo 'Clean unauthenticated SDK commit fetch failed.'
    fi
else
    echo 'Clean unauthenticated SDK HEAD access failed.'
fi

if fetch_with_token 'invalid-probe-token-not-a-credential' ls-remote --exit-code "$SDK_URL" HEAD >/dev/null 2>&1; then
    echo 'SDK repository permits access without a valid token; authentication is unproven.' >&2
    exit 1
fi
if ! fetch_with_token "$token" ls-remote --exit-code "$SDK_URL" HEAD >/dev/null 2>&1; then
    echo 'SDK repository access probe failed.' >&2
    exit 1
fi
if ! fetch_with_token "$token" -C "$REPO" fetch --quiet --depth=1 --no-tags "$SDK_URL" "$SDK_COMMIT" >/dev/null 2>&1; then
    echo 'SDK repository reachable, but pinned commit fetch failed.' >&2
    exit 1
fi
unset token candidate
if ! fetched=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{commit}' 2>/dev/null) ||
    ! tree=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{tree}' 2>/dev/null) ||
    [ "$fetched" != "$SDK_COMMIT" ] || [ "$tree" != "$SDK_TREE" ]; then
    echo 'SDK fetched commit or tree verification failed.' >&2
    exit 1
fi
echo 'SDK repository and pinned commit accessible with plugin job token.'
