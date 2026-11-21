#!/bin/sh
set -eu
umask 077

SDK=$1
HOST=$2
if command -v cygpath >/dev/null 2>&1; then
    SDK=$(cygpath -u "$SDK")
    HOST=$(cygpath -u "$HOST")
fi
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin" "$WORK/project" "$WORK/gradle/wrapper/dists/gradle-8.14.5-bin/690y85m0j9nfaub7xoiayko8a/gradle-8.14.5/bin"
export FIXTURE_SDK="$SDK" FIXTURE_HOST="$HOST" TEST_WORK="$WORK"

cat > "$WORK/bin/git" <<'EOF'
#!/bin/sh
case " $* " in
    *' fetch '*)
        [ "${CI_JOB_TOKEN:-}" = synthetic-token ] || exit 1
        case " $* " in *' 86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3 '*) ;; *) exit 1 ;; esac
        [ -n "${GIT_ASKPASS:-}" ] || exit 1
        [ "${GIT_TRACE:-}" = "" ] || exit 1
        [ "${GIT_CONFIG_GLOBAL:-}" = /dev/null ] || exit 1
        case " $* " in *' --filter=blob:none '*) exit 1 ;; esac
        [ ! -f "$TEST_WORK/fail-fetch" ] || exit 1
        ;;
    *' checkout '*)
        [ -z "${CI_JOB_TOKEN:-}" ] || exit 1
        [ -z "${job_token:-}" ] || exit 1
        case " $* " in *' ci/NormalizeSdkAarModes.java '*) ;; *) exit 1 ;; esac
        mkdir -p "$2/ci" "$2/weartak-plugin-host-services-sdk"
        cp "$TEST_WORK/builder" "$2/ci/build_plugin_sdk.sh"
        touch "$2/ci/plugin-sdk.json"
        ;;
    *)
        [ -z "${CI_JOB_TOKEN:-}" ] || exit 1
        [ -z "${job_token:-}" ] || exit 1
        ;;
esac
EOF
cat > "$WORK/builder" <<'EOF'
#!/bin/sh
set -eu
[ "${CI_JOB_TOKEN:-}" = synthetic-token ] || exit 1
unset CI_JOB_TOKEN
[ -z "${GIT_ASKPASS:-}" ] || exit 1
[ ! -f "$TEST_WORK/fail-builder" ] || exit 1
dir=.gradle/sdk/35b294158c60-a818af15b332/build/outputs/aar
mkdir -p "$dir"
cp "$FIXTURE_SDK" "$dir/weartak-plugin-sdk-release.aar"
[ ! -f "$TEST_WORK/fail-after-sdk" ] || exit 1
EOF
cat > "$WORK/bin/uname" <<'EOF'
#!/bin/sh
echo Linux
EOF
cat > "$WORK/bin/jq" <<'EOF'
#!/bin/sh
case "$2" in
    .commit) echo 35b294158c60ab455eb27ad7e69407efc6a6affc ;;
    .overlay.source_sha256) echo a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6 ;;
    .release_sha256.linux) echo c593f20d0a8a4959f56dd4b37ccf207757e2bd75c31f6754ff4a2d1de1760051 ;;
    *) exit 1 ;;
esac
EOF
GRADLE="$WORK/gradle/wrapper/dists/gradle-8.14.5-bin/690y85m0j9nfaub7xoiayko8a/gradle-8.14.5/bin/gradle"
cat > "$GRADLE" <<'EOF'
#!/bin/sh
set -eu
[ -z "${CI_JOB_TOKEN:-}" ]
[ -z "${job_token:-}" ]
[ -z "${GIT_CONFIG_PARAMETERS:-}" ]
[ "$1" = -p ]
[ ! -f "$TEST_WORK/fail-gradle" ] || exit 1
dest="$2/build/outputs/aar"
mkdir -p "$dest"
cp "$FIXTURE_HOST" "$dest/weartak-plugin-host-services-sdk-release.aar"
EOF
chmod 700 "$WORK/bin/git" "$WORK/bin/uname" "$WORK/bin/jq" "$GRADLE"

run_preparation() {
    PATH="$WORK/bin:$PATH" CI=true CI_JOB_TOKEN=synthetic-token GIT_TRACE=1 \
        CI_PROJECT_DIR="$WORK/project" GRADLE_USER_HOME="$WORK/gradle" \
        sh "$ROOT/ci/prepare_pinned_plugin_sdk.sh"
}
run_preparation > "$WORK/output" 2> "$WORK/errors"
cmp "$SDK" "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar"
cmp "$HOST" "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar"
if grep -q synthetic-token "$WORK/output" "$WORK/errors"; then exit 1; fi

cp "$SDK" "$WORK/bad-sdk.aar"
printf 'x' >> "$WORK/bad-sdk.aar"
if FIXTURE_SDK="$WORK/bad-sdk.aar" run_preparation > "$WORK/output" 2> "$WORK/errors"; then exit 1; fi
grep -q 'Unexpected plugin SDK AAR hash' "$WORK/errors"
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar" ]

if FIXTURE_HOST="$SDK" run_preparation > "$WORK/output" 2> "$WORK/errors"; then exit 1; fi
grep -q 'Unexpected host-services SDK contract classes' "$WORK/errors"
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar" ]

for failure in fail-builder fail-gradle; do
    touch "$WORK/$failure"
    if run_preparation > "$WORK/output" 2> "$WORK/errors"; then exit 1; fi
    if grep -q synthetic-token "$WORK/output" "$WORK/errors"; then exit 1; fi
    [ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
    [ ! -e "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar" ]
    [ -z "$(ls -A "$WORK/project/.gradle")" ]
    rm "$WORK/$failure"
done

touch "$WORK/fail-fetch"
if run_preparation > "$WORK/output" 2> "$WORK/errors"; then exit 1; fi
grep -q 'Pinned core source fetch failed' "$WORK/errors"
if grep -q synthetic-token "$WORK/output" "$WORK/errors"; then exit 1; fi
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar" ]

cp "$SDK" "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar"
cp "$HOST" "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar"
if PATH="$WORK/bin:$PATH" CI=true CI_JOB_TOKEN= CI_PROJECT_DIR="$WORK/project" \
    GRADLE_USER_HOME="$WORK/gradle" sh "$ROOT/ci/prepare_pinned_plugin_sdk.sh" >"$WORK/output" 2>"$WORK/errors"; then
    exit 1
fi
grep -q 'GitLab CI_JOB_TOKEN is required' "$WORK/errors"
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar" ]

rm "$WORK/fail-fetch"
touch "$WORK/fail-after-sdk"
if CI_SERVER_HOST=git.tak.gov CI_PROJECT_ID=6786 CI_COMMIT_BRANCH=aegorsuch-weartak-313-ditto-ownership-bridge \
    CI_JOB_NAME=temporary_sdk_hash_diagnostic WEARTAK_SDK_HASH_DIAGNOSTIC=true \
    run_preparation >"$WORK/output" 2>"$WORK/errors"; then exit 1; fi
diagnostic="$WORK/project/.gradle/sdk-hash-diagnostic"
cmp "$SDK" "$diagnostic/unverified-sdk.aar"
grep -q 'checksum failure remains enforced' "$diagnostic/build-metadata.txt"
if grep -q synthetic-token "$WORK/output" "$WORK/errors" "$diagnostic/build-metadata.txt"; then exit 1; fi
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-host-services-sdk-release.aar" ]
rm "$diagnostic/unverified-sdk.aar" "$diagnostic/build-metadata.txt"
if CI_SERVER_HOST=git.tak.gov CI_PROJECT_ID=6786 CI_COMMIT_BRANCH=aegorsuch-weartak-313-ditto-ownership-bridge \
    CI_JOB_NAME=plugin_tests WEARTAK_SDK_HASH_DIAGNOSTIC=true \
    run_preparation >"$WORK/output" 2>"$WORK/errors"; then exit 1; fi
[ ! -e "$diagnostic/unverified-sdk.aar" ]
[ ! -e "$diagnostic/build-metadata.txt" ]
if CI_SERVER_HOST=git.tak.gov CI_PROJECT_ID=6786 CI_COMMIT_BRANCH=aegorsuch-weartak-313-ditto-ownership-bridge \
    CI_JOB_NAME=temporary_sdk_hash_diagnostic CI_DEBUG_TRACE=true WEARTAK_SDK_HASH_DIAGNOSTIC=true \
    run_preparation >"$WORK/output" 2>"$WORK/errors"; then exit 1; fi
[ ! -e "$diagnostic/unverified-sdk.aar" ]
[ ! -e "$diagnostic/build-metadata.txt" ]
echo 'SDK transition offline tests passed.'
