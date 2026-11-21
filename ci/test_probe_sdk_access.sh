#!/bin/sh
set -eu
umask 077
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
trap 'exit 1' HUP INT TERM
mkdir -p "$WORK/bin" "$WORK/tmp"
cat > "$WORK/bin/git" <<'EOF'
#!/bin/sh
[ -z "${CI_JOB_TOKEN:-}" ] || exit 1
[ -z "${GIT_TRACE:-}" ] || exit 1
[ -z "${HTTPS_PROXY:-}" ] || exit 1
fixture=$(dirname "$0")
case " $* " in
    *' init '*)
        [ -z "${GIT_CONFIG_VALUE_0:-}" ] || exit 1
        ;;
    *' ls-remote '*)
        [ "${GIT_CONFIG_KEY_0:-}" = 'http.https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/.extraHeader' ] || exit 1
        invalid="Authorization: Basic $(printf 'gitlab-ci-token:invalid-probe-token-not-a-credential' | base64 | tr -d '\r\n')"
        if [ "${GIT_CONFIG_VALUE_0:-}" = "$invalid" ]; then
            [ -f "$fixture/allow_invalid" ] && exit 0
            exit 1
        fi
        [ "${GIT_CONFIG_VALUE_0:-}" = "Authorization: Basic $(printf 'gitlab-ci-token:synthetic-secret' | base64 | tr -d '\r\n')" ] || exit 1
        case " $* " in *' http.followRedirects=false '*' https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git HEAD '*) ;; *) exit 1 ;; esac
        if [ -f "$fixture/fail_access" ]; then echo synthetic-secret >&2; exit 1; fi
        ;;
    *' fetch '*)
        [ -n "${GIT_CONFIG_VALUE_0:-}" ] || exit 1
        case " $* " in *' https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git 35b294158c60ab455eb27ad7e69407efc6a6affc '*) ;; *) exit 1 ;; esac
        if [ -f "$fixture/fail_fetch" ]; then echo synthetic-secret >&2; exit 1; fi
        ;;
    *' rev-parse '*)
        [ -z "${GIT_CONFIG_VALUE_0:-}" ] || exit 1
        if [ -f "$fixture/bad_commit" ]; then echo bad; exit; fi
        printf '%s\n' 35b294158c60ab455eb27ad7e69407efc6a6affc
        ;;
    *) exit 1 ;;
esac
EOF
chmod 700 "$WORK/bin/git"

run_probe() {
    PATH="$WORK/bin:$PATH" TMPDIR="$WORK/tmp" GIT_TRACE=1 HTTPS_PROXY=invalid \
        CI=true CI_SERVER_HOST=git.tak.gov CI_PROJECT_ID=6786 \
        CI_JOB_TOKEN='synthetic-secret' sh "$ROOT/probe_sdk_access.sh"
}

output=$(run_probe 2>&1)
[ "$output" = 'SDK repository and pinned commit accessible with plugin job token.' ]
case "$output" in *synthetic-secret*) exit 1;; esac

for failure in invalid access fetch commit; do
    case "$failure" in
        invalid) marker=allow_invalid; expected='SDK repository permits access without a valid token; authentication is unproven.' ;;
        access) marker=fail_access; expected='SDK repository access probe failed.' ;;
        fetch) marker=fail_fetch; expected='SDK repository reachable, but pinned commit fetch failed.' ;;
        commit) marker=bad_commit; expected='SDK fetched commit verification failed.' ;;
    esac
    touch "$WORK/bin/$marker"
    if run_probe >"$WORK/output" 2>&1; then exit 1; fi
    [ "$(cat "$WORK/output")" = "$expected" ]
    if grep -q 'synthetic-secret' "$WORK/output"; then exit 1; fi
    [ -z "$(ls -A "$WORK/tmp")" ]
    rm "$WORK/bin/$marker"
done

if PATH="$WORK/bin:$PATH" CI=true CI_SERVER_HOST=wrong.example CI_PROJECT_ID=6786 \
    CI_JOB_TOKEN='synthetic-secret' sh "$ROOT/probe_sdk_access.sh" >"$WORK/output" 2>&1; then
    exit 1
fi
grep -q 'Probe requires a Ditto project CI job token' "$WORK/output"
if grep -q 'synthetic-secret' "$WORK/output"; then exit 1; fi
echo 'Probe offline tests passed.'
