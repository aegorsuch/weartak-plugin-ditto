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
    *' --version '*)
        echo 'git version 2.45.0'
        ;;
    *' init '*)
        [ -z "${GIT_CONFIG_VALUE_0:-}" ] || exit 1
        ;;
    *' config --get-urlmatch '*)
        [ "${GIT_CONFIG_KEY_0:-}" = 'http.https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/.extraHeader' ] || exit 1
        if [ -f "$fixture/bad_header" ]; then echo wrong; exit 0; fi
        printf '%s\n' "$GIT_CONFIG_VALUE_0"
        ;;
    *' ls-remote '*)
        if [ -z "${GIT_CONFIG_VALUE_0:-}" ]; then
            [ -f "$fixture/allow_anon" ] || exit 1
        else
            [ "${GIT_CONFIG_KEY_0:-}" = 'http.https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git/.extraHeader' ] || exit 1
            invalid="Authorization: Basic $(printf 'gitlab-ci-token:invalid-probe-token-not-a-credential' | base64 | tr -d '\r\n')"
            if [ "${GIT_CONFIG_VALUE_0:-}" = "$invalid" ]; then
                if [ ! -f "$fixture/allow_invalid" ]; then
                    if [ -f "$fixture/invalid_network" ]; then echo 'could not resolve host' >&2; else echo 'Authentication failed' >&2; fi
                    exit 1
                fi
            else
                [ "${GIT_CONFIG_VALUE_0:-}" = "Authorization: Basic $(printf 'gitlab-ci-token:synthetic-secret' | base64 | tr -d '\r\n')" ] || exit 1
                if [ -f "$fixture/fail_access" ]; then echo synthetic-secret >&2; exit 1; fi
            fi
        fi
        case " $* " in *' http.followRedirects=false '*' https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git '*) ;; *) exit 1 ;; esac
        case " $* " in
            *' refs/heads/aegorsuch-weartak-313-ditto-runtime-sdk '*) ref=refs/heads/aegorsuch-weartak-313-ditto-runtime-sdk ;;
            *' HEAD '*) ref=HEAD ;;
            *) exit 1 ;;
        esac
        if [ -f "$fixture/empty_ref" ]; then exit 0; fi
        printf '35b294158c60ab455eb27ad7e69407efc6a6affc\t%s\n' "$ref"
        ;;
    *' fetch '*)
        if [ -z "${GIT_CONFIG_VALUE_0:-}" ]; then
            [ -f "$fixture/allow_anon" ] && exit 0
            exit 1
        fi
        case " $* " in *' https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git 35b294158c60ab455eb27ad7e69407efc6a6affc '*) ;; *) exit 1 ;; esac
        if [ -f "$fixture/fail_fetch" ]; then echo synthetic-secret >&2; exit 1; fi
        ;;
    *' rev-parse '*)
        [ -z "${GIT_CONFIG_VALUE_0:-}" ] || exit 1
        if [ -f "$fixture/bad_commit" ]; then echo bad; exit; fi
        case " $* " in
            *' FETCH_HEAD^{tree} '*) echo 6b6f54f99266a1a172e3e0b04a8f74402cbf54a9 ;;
            *) echo 35b294158c60ab455eb27ad7e69407efc6a6affc ;;
        esac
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
printf '%s\n' "$output" | grep -Fxq 'Clean unauthenticated SDK HEAD access failed.'
printf '%s\n' "$output" | grep -Fxq 'SDK repository and pinned commit accessible with plugin job token.'
case "$output" in *synthetic-secret*) exit 1;; esac

touch "$WORK/bin/allow_anon" "$WORK/bin/allow_invalid"
if run_probe >"$WORK/output" 2>&1; then exit 1; fi
grep -q 'Clean unauthenticated SDK commit and tree verified.' "$WORK/output"
grep -q 'SDK repository permits access without a valid token' "$WORK/output"
rm "$WORK/bin/allow_anon" "$WORK/bin/allow_invalid"

touch "$WORK/bin/allow_anon"
if run_probe >"$WORK/output" 2>&1; then exit 1; fi
grep -Fxq 'Clean unauthenticated pinned SDK branch ref verified.' "$WORK/output"
grep -Fxq 'Anonymous SDK access prevents proving job-token authorization.' "$WORK/output"
rm "$WORK/bin/allow_anon"

for failure in invalid header empty network access fetch commit; do
    case "$failure" in
        invalid) marker=allow_invalid; expected='SDK repository permits access without a valid token; authentication is unproven.' ;;
        header) marker=bad_header; expected='SDK URL-scoped Git header configuration unsupported or mismatched.' ;;
        empty) marker=empty_ref; expected='Invalid-token control returned no valid ref; authentication is unproven.' ;;
        network) marker=invalid_network; expected='Invalid-token failure does not establish authentication rejection.' ;;
        access) marker=fail_access; expected='SDK repository access probe failed.' ;;
        fetch) marker=fail_fetch; expected='SDK repository reachable, but pinned commit fetch failed.' ;;
        commit) marker=bad_commit; expected='SDK fetched commit or tree verification failed.' ;;
    esac
    touch "$WORK/bin/$marker"
    if [ "$failure" = empty ]; then touch "$WORK/bin/allow_invalid"; fi
    if run_probe >"$WORK/output" 2>&1; then exit 1; fi
    grep -Fxq "$expected" "$WORK/output"
    if grep -q 'synthetic-secret' "$WORK/output"; then exit 1; fi
    [ -z "$(ls -A "$WORK/tmp")" ]
    rm "$WORK/bin/$marker"
    if [ "$failure" = empty ]; then rm "$WORK/bin/allow_invalid"; fi
done

if PATH="$WORK/bin:$PATH" CI=true CI_SERVER_HOST=wrong.example CI_PROJECT_ID=6786 \
    CI_JOB_TOKEN='synthetic-secret' sh "$ROOT/probe_sdk_access.sh" >"$WORK/output" 2>&1; then
    exit 1
fi
grep -q 'Probe requires a Ditto project CI job token' "$WORK/output"
if grep -q 'synthetic-secret' "$WORK/output"; then exit 1; fi
echo 'Probe offline tests passed.'
