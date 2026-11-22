#!/bin/sh
set +x
set -eu
umask 077

PROJECT_ROOT="${CI_PROJECT_DIR:-$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)}"
CORE_BUILDER_COMMIT="86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3"
CORE_BUILDER_TREE="b73301802e4031ffe5fcae7429775e77a295bb5b"
CORE_REPOSITORY="https://git.tak.gov/core/weartak-core/wearos-tak-civ.git"

mkdir -p "$PROJECT_ROOT/.gradle"
SDK_AAR="$PROJECT_ROOT/.gradle/verified-weartak-plugin-sdk-release.aar"
rm -f "$SDK_AAR"
if [ -z "${CI_JOB_TOKEN:-}" ]; then
    echo "GitLab CI_JOB_TOKEN is required for the pinned SDK" >&2
    exit 1
fi
unset job_token
job_token=$CI_JOB_TOKEN
unset CI_JOB_TOKEN
WORK_ROOT="$(mktemp -d "$PROJECT_ROOT/.gradle/ci-plugin-sdk.XXXXXX")"
published=false
trap 'unset job_token; if [ "$published" != true ]; then rm -f "$SDK_AAR"; fi; rm -rf "$WORK_ROOT"' EXIT
trap 'exit 1' HUP INT TERM

for name in $(env | sed -n 's/^\(GIT_[A-Za-z0-9_]*\)=.*/\1/p'); do
    case "$name" in
        GIT_SSL_CAINFO|GIT_SSL_CAPATH) ;;
        *) unset "$name" ;;
    esac
done
export GIT_CONFIG_NOSYSTEM=1
export GIT_CONFIG_GLOBAL=/dev/null
export GIT_TERMINAL_PROMPT=0

ASKPASS="$WORK_ROOT/askpass.sh"
cat > "$ASKPASS" <<'EOF'
#!/bin/sh
case "$1" in
    *Username*) printf '%s\n' 'gitlab-ci-token' ;;
    *Password*) printf '%s\n' "$CI_JOB_TOKEN" ;;
    *) exit 1 ;;
esac
EOF
chmod 700 "$ASKPASS"

CORE_ROOT="$WORK_ROOT/core"
mkdir -p "$CORE_ROOT"
git -C "$CORE_ROOT" -c core.hooksPath=/dev/null init --quiet --template=
git -C "$CORE_ROOT" remote add origin "$CORE_REPOSITORY"

INPUTS="
ci/build_plugin_sdk.sh
ci/build_plugin_sdk.py
ci/NormalizeSdkAarModes.java
ci/plugin-sdk.json
ci/plugin-sdk-transport/.gitattributes
ci/plugin-sdk-transport/overlay-source.sha256
ci/plugin-sdk-transport/transport-v1-overlay.zip
"
(
    export GIT_ASKPASS="$ASKPASS"
    export CI_JOB_TOKEN="$job_token"
    echo "Fetching pinned core SDK build inputs" >&2
    if ! git -C "$CORE_ROOT" -c credential.helper= -c http.followRedirects=false \
        -c core.hooksPath=/dev/null fetch --quiet --depth=1 origin "$CORE_BUILDER_COMMIT" >/dev/null 2>&1; then
        echo "Pinned core source fetch failed" >&2
        exit 1
    fi
)
echo "Materializing pinned core inputs without job token" >&2
[ "$(git -C "$CORE_ROOT" rev-parse "$CORE_BUILDER_COMMIT^{tree}")" = "$CORE_BUILDER_TREE" ] || {
    echo "Unexpected core SDK builder tree" >&2; exit 1;
}
for path in $INPUTS; do
    git -C "$CORE_ROOT" cat-file -e "$CORE_BUILDER_COMMIT:$path"
done
git -C "$CORE_ROOT" -c core.hooksPath=/dev/null -c core.autocrlf=false \
    checkout "$CORE_BUILDER_COMMIT" -- $INPUTS
cp "$PROJECT_ROOT/ci/plugin-sdk.json" "$CORE_ROOT/ci/plugin-sdk.json"

case "$(uname -s)" in
    Linux*)
        SDK_PLATFORM="linux"
        (cd "$CORE_ROOT" && CI_JOB_TOKEN="$job_token" sh ci/build_plugin_sdk.sh) >&2
        ;;
    MINGW*|MSYS*|CYGWIN*)
        SDK_PLATFORM="windows"
        (cd "$CORE_ROOT" && CI_JOB_TOKEN="$job_token" python ci/build_plugin_sdk.py) >&2
        ;;
    *)
        echo "Unsupported plugin SDK build platform" >&2
        exit 1
        ;;
esac
unset job_token

PIN="$CORE_ROOT/ci/plugin-sdk.json"
SDK_COMMIT="$(jq -er .commit "$PIN")"
OVERLAY_SHA="$(jq -er .overlay.source_sha256 "$PIN")"
SDK_ID="$(printf '%s' "$SDK_COMMIT" | cut -c1-12)-$(printf '%s' "$OVERLAY_SHA" | cut -c1-12)"
SOURCE_AAR="$CORE_ROOT/.gradle/sdk/$SDK_ID/build/outputs/aar/weartak-plugin-sdk-release.aar"
EXPECTED_SHA="$(jq -er ".release_sha256.$SDK_PLATFORM" "$PIN")"

[ -f "$SOURCE_AAR" ] || { echo "Verified plugin SDK AAR was not produced" >&2; exit 1; }
ACTUAL_SHA="$(sha256sum "$SOURCE_AAR" | awk '{print $1}')"
[ "$ACTUAL_SHA" = "$EXPECTED_SHA" ] || { echo "Unexpected plugin SDK AAR hash" >&2; exit 1; }
cp "$SOURCE_AAR" "$SDK_AAR"
SDK_COPIED_SHA="$(sha256sum "$SDK_AAR" | awk '{print $1}')"
[ "$SDK_COPIED_SHA" = "$EXPECTED_SHA" ] || { echo "Plugin SDK AAR copy checksum mismatch" >&2; exit 1; }
published=true
printf '%s\n' "$SDK_AAR"
