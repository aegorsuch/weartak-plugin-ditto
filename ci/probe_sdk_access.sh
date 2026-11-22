#!/bin/sh
set +x
set -eu
umask 077

SDK_URL='https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git'
SDK_COMMIT='35b294158c60ab455eb27ad7e69407efc6a6affc'
SDK_TREE='6b6f54f99266a1a172e3e0b04a8f74402cbf54a9'
SDK_REF='refs/heads/aegorsuch-weartak-313-ditto-runtime-sdk'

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
version=$(clean_git --version 2>/dev/null) || version=
case "$version" in
    'git version '[0-9]*) printf '%s\n' "$version" | awk '{ if ($3 ~ /^[0-9][0-9A-Za-z.+-]*$/) print "Git version " $3; else print "Git version unavailable." }' ;;
    *) echo 'Git launcher version unavailable.' ;;
esac

valid_ref() {
    printf '%s\n' "$1" | awk -v ref="$2" -v oid="$3" '
        NR == 1 && NF == 2 && length($1) == 40 && $1 ~ /^[0-9a-f]+$/ &&
            $2 == ref && (oid == "" || $1 == oid) { valid = 1; next }
        { valid = 0; invalid = 1 }
        END { exit !(NR == 1 && valid && !invalid) }
    '
}

classify_failure() {
    case "$1" in
        *'Authentication failed'*|*'403'*|*'401'*|*'access denied'*|*'could not read Username'*|*'terminal prompts disabled'*)
            echo 'Failure category: authentication or authorization.' ;;
        *"couldn't find remote ref"*|*'not our ref'*|*'unadvertised object'*)
            echo 'Failure category: requested ref unavailable or not advertised.' ;;
        *'SSL'*|*'certificate'*|*'TLS'*)
            echo 'Failure category: TLS or certificate.' ;;
        *'resolve host'*|*'connect to'*|*'timed out'*|*'Connection refused'*)
            echo 'Failure category: network.' ;;
        *'not found'*|*'404'*)
            echo 'Failure category: repository or ref not found.' ;;
        *) echo 'Failure category: unclassified.' ;;
    esac
}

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
            expected="Authorization: Basic $encoded"
            GIT_CONFIG_PARAMETERS="'\''http.https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/.extraHeader=Authorization: Basic $encoded'\''"
            export GIT_CONFIG_PARAMETERS
            unset token encoded
            git=$1
            repo=$2
            shift 2
            actual=$("$git" -C "$repo" config --get-urlmatch http.extraHeader \
                https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/info/refs) || exit 78
            [ "$actual" = "$expected" ] || exit 78
            unset actual expected
            exec "$git" -C "$repo" "$@"
        ' sh "$GIT_BIN" "$REPO" -c core.hooksPath=/dev/null -c credential.helper= \
        -c http.followRedirects=false "$@"
}

anon_access=0
if refs=$(clean_git -C "$REPO" ls-remote --exit-code "$SDK_URL" HEAD 2>&1); then
    if valid_ref "$refs" HEAD ''; then
        echo 'Clean unauthenticated SDK HEAD ref verified.'
        anon_access=1
    else
        echo 'Clean unauthenticated SDK HEAD returned no valid ref.'
    fi
else
    echo 'Clean unauthenticated SDK HEAD access failed.'
    classify_failure "$refs"
fi
if branch=$(clean_git -C "$REPO" ls-remote --exit-code "$SDK_URL" "$SDK_REF" 2>&1); then
    if valid_ref "$branch" "$SDK_REF" "$SDK_COMMIT"; then
        echo 'Clean unauthenticated pinned SDK branch ref verified.'
        anon_access=1
    else
        echo 'Clean unauthenticated SDK branch ref missing, malformed, or changed.'
    fi
else
    echo 'Clean unauthenticated SDK branch ref unavailable.'
    classify_failure "$branch"
fi
if error=$(clean_git -C "$REPO" fetch --quiet --depth=1 --no-tags "$SDK_URL" "$SDK_COMMIT" 2>&1); then
    anon_commit=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{commit}' 2>/dev/null) || anon_commit=
    anon_tree=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{tree}' 2>/dev/null) || anon_tree=
    if [ "$anon_commit" = "$SDK_COMMIT" ] && [ "$anon_tree" = "$SDK_TREE" ]; then
        echo 'Clean unauthenticated SDK commit and tree verified.'
        anon_access=1
    else
        echo 'Clean unauthenticated SDK commit or tree verification failed.'
    fi
else
    echo 'Clean unauthenticated SDK commit fetch failed.'
    classify_failure "$error"
fi

if refs=$(fetch_with_token 'invalid-probe-token-not-a-credential' ls-remote --exit-code "$SDK_URL" HEAD 2>&1); then
    if valid_ref "$refs" HEAD ''; then
        echo 'SDK repository permits access without a valid token; authentication is unproven.' >&2
    else
        echo 'Invalid-token control returned no valid ref; authentication is unproven.' >&2
    fi
    exit 1
else
    code=$?
    if [ "$code" -eq 78 ]; then
        echo 'SDK URL-scoped Git header configuration unsupported or mismatched.' >&2
        exit 1
    fi
    echo 'SDK URL-scoped Git header configuration verified.'
    echo 'Invalid-token control did not obtain a verified SDK ref.'
    classify_failure "$refs"
    case "$refs" in
        *'Authentication failed'*|*'403'*|*'401'*|*'access denied'*|*'could not read Username'*|*'terminal prompts disabled'*) ;;
        *) echo 'Invalid-token failure does not establish authentication rejection.' >&2; exit 1 ;;
    esac
fi
if [ "$anon_access" -ne 0 ]; then
    echo 'Anonymous SDK access prevents proving job-token authorization.' >&2
    exit 1
fi
if refs=$(fetch_with_token "$token" ls-remote --exit-code "$SDK_URL" HEAD 2>&1); then
    if ! valid_ref "$refs" HEAD ''; then
        echo 'SDK job-token probe returned no valid HEAD ref.' >&2
        exit 1
    fi
else
    code=$?
    if [ "$code" -eq 78 ]; then
        echo 'SDK URL-scoped Git header configuration unsupported or mismatched.' >&2
        exit 1
    fi
    echo 'SDK repository access probe failed.' >&2
    classify_failure "$refs" >&2
    exit 1
fi
if branch=$(fetch_with_token "$token" ls-remote --exit-code "$SDK_URL" "$SDK_REF" 2>&1); then
    if valid_ref "$branch" "$SDK_REF" "$SDK_COMMIT"; then
        echo 'SDK job-token pinned branch ref verified.'
    else
        echo 'SDK job-token branch ref missing, malformed, or changed.'
    fi
else
    echo 'SDK job-token branch ref unavailable.'
    classify_failure "$branch"
fi
if error=$(fetch_with_token "$token" fetch --quiet --depth=1 --no-tags "$SDK_URL" "$SDK_COMMIT" 2>&1); then
    :
else
    echo 'SDK repository reachable, but pinned commit fetch failed.' >&2
    classify_failure "$error" >&2
    exit 1
fi
unset token candidate refs branch error
if ! fetched=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{commit}' 2>/dev/null) ||
    ! tree=$(clean_git -C "$REPO" rev-parse --verify 'FETCH_HEAD^{tree}' 2>/dev/null) ||
    [ "$fetched" != "$SDK_COMMIT" ] || [ "$tree" != "$SDK_TREE" ]; then
    echo 'SDK fetched commit or tree verification failed.' >&2
    exit 1
fi
echo 'SDK repository and pinned commit accessible with plugin job token.'
