#!/bin/sh
set -eu
umask 077

SDK=$1
if command -v cygpath >/dev/null 2>&1; then SDK=$(cygpath -u "$SDK"); fi
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin" "$WORK/project/ci"
cp "$ROOT/ci/plugin-sdk.json" "$WORK/project/ci/plugin-sdk.json"
cat > "$WORK/expected-plugin-sdk.json" <<'EOF'
{
  "repository": "https://git.tak.gov/weartak-plugins/weartak-plugin-sdk.git",
  "commit": "7d01155f51a2e00835406dd4ee3f68ef6cd49c22",
  "tree": "a1b9a099700b00667d471a5e8a256b3fe242b294",
  "overlay": {
    "archive": "ci/plugin-sdk-transport/transport-v1-overlay.zip",
    "archive_sha256": "a51f54fbfc1c95a9583ac97daeec2f957fb42de87d27a9bbd823597184033ffd",
    "inventory": "ci/plugin-sdk-transport/overlay-source.sha256",
    "source_sha256": "a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6"
  },
  "release_sha256": {
    "windows": null,
    "linux": "a419d47bdd69dfde5e516d60e309ebd5857d4dd6578a608fe6e5939ac195090c"
  }
}
EOF
tr -d '\r' < "$WORK/project/ci/plugin-sdk.json" > "$WORK/plugin-sdk.normalized.json"
cmp "$WORK/plugin-sdk.normalized.json" "$WORK/expected-plugin-sdk.json"
export FIXTURE_SDK="$SDK" TEST_WORK="$WORK"
FIXTURE_SHA=$(sha256sum "$SDK" | awk '{print $1}')
case "$FIXTURE_SHA" in
    a419d47bdd69dfde5e516d60e309ebd5857d4dd6578a608fe6e5939ac195090c) ;;
    *) echo "Unexpected SDK test fixture hash" >&2; exit 1 ;;
esac
export FIXTURE_SHA

cat > "$WORK/bin/git" <<'EOF'
#!/bin/sh
case " $* " in
    *' fetch '*)
        [ "${CI_JOB_TOKEN:-}" = synthetic-token ] || exit 1
        case " $* " in *' 86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3 '*) ;; *) exit 1 ;; esac
        [ -n "${GIT_ASKPASS:-}" ] && [ -z "${GIT_TRACE:-}" ] || exit 1
        [ "${GIT_CONFIG_GLOBAL:-}" = /dev/null ] || exit 1
        [ ! -f "$TEST_WORK/fail-fetch" ] || exit 1
        ;;
    *' rev-parse '*)
        [ -z "${CI_JOB_TOKEN:-}" ] || exit 1
        if [ -f "$TEST_WORK/bad-tree" ]; then echo bad; else echo b73301802e4031ffe5fcae7429775e77a295bb5b; fi
        ;;
    *' checkout '*)
        [ -z "${CI_JOB_TOKEN:-}" ] && [ -z "${job_token:-}" ] || exit 1
        case " $* " in *' ci/NormalizeSdkAarModes.java '*) ;; *) exit 1 ;; esac
        mkdir -p "$2/ci"
        cp "$TEST_WORK/builder" "$2/ci/build_plugin_sdk.sh"
        ;;
    *)
        [ -z "${CI_JOB_TOKEN:-}" ] && [ -z "${job_token:-}" ] || exit 1
        ;;
esac
EOF
cat > "$WORK/builder" <<'EOF'
#!/bin/sh
set -eu
[ "${CI_JOB_TOKEN:-}" = synthetic-token ] || exit 1
cmp ci/plugin-sdk.json "$TEST_WORK/project/ci/plugin-sdk.json"
[ ! -f "$TEST_WORK/fail-builder" ] || exit 1
dir=.gradle/sdk/7d01155f51a2-a818af15b332/build/outputs/aar
mkdir -p "$dir"
cp "$FIXTURE_SDK" "$dir/weartak-plugin-sdk-release.aar"
if [ -f "$TEST_WORK/bad-sdk" ]; then printf x >> "$dir/weartak-plugin-sdk-release.aar"; fi
EOF
cat > "$WORK/bin/uname" <<'EOF'
#!/bin/sh
echo "${FAKE_UNAME:-Linux}"
EOF
cat > "$WORK/bin/jq" <<'EOF'
#!/bin/sh
case "$2" in
    .commit) echo 7d01155f51a2e00835406dd4ee3f68ef6cd49c22 ;;
    .overlay.source_sha256) echo a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6 ;;
    .release_sha256.linux) echo "$FIXTURE_SHA" ;;
    *) exit 1 ;;
esac
EOF
chmod 700 "$WORK/bin/git" "$WORK/bin/uname" "$WORK/bin/jq"

run_preparation() {
    PATH="$WORK/bin:$PATH" CI_JOB_TOKEN=synthetic-token GIT_TRACE=1 \
        CI_PROJECT_DIR="$WORK/project" sh "$ROOT/ci/prepare_pinned_plugin_sdk.sh"
}
run_preparation > "$WORK/output" 2> "$WORK/errors"
cmp "$SDK" "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar"
if grep -q synthetic-token "$WORK/output" "$WORK/errors"; then exit 1; fi

if FAKE_UNAME=MINGW64_NT run_preparation > "$WORK/output" 2> "$WORK/errors"; then exit 1; fi
grep -q 'No verified combined plugin SDK artifact hash for Windows' "$WORK/errors"
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]

for failure in fail-fetch bad-tree fail-builder bad-sdk; do
    touch "$WORK/$failure"
    if run_preparation > "$WORK/output" 2> "$WORK/errors"; then exit 1; fi
    if grep -q synthetic-token "$WORK/output" "$WORK/errors"; then exit 1; fi
    [ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
    [ -z "$(ls -A "$WORK/project/.gradle")" ]
    rm "$WORK/$failure"
done

cp "$SDK" "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar"
if PATH="$WORK/bin:$PATH" CI_JOB_TOKEN= CI_PROJECT_DIR="$WORK/project" \
    sh "$ROOT/ci/prepare_pinned_plugin_sdk.sh" >"$WORK/output" 2>"$WORK/errors"; then exit 1; fi
grep -q 'GitLab CI_JOB_TOKEN is required' "$WORK/errors"
[ ! -e "$WORK/project/.gradle/verified-weartak-plugin-sdk-release.aar" ]
echo 'SDK transition offline tests passed.'
