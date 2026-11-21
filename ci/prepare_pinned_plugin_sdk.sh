#!/bin/sh
set +x
set -eu
umask 077

PROJECT_ROOT="${CI_PROJECT_DIR:-$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)}"
CORE_BUILDER_COMMIT="86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3"
CORE_REPOSITORY="https://git.tak.gov/core/weartak-core/wearos-tak-civ.git"

mkdir -p "$PROJECT_ROOT/.gradle"
SDK_AAR="$PROJECT_ROOT/.gradle/verified-weartak-plugin-sdk-release.aar"
rm -f "$SDK_AAR"
HOST_SDK_AAR="$PROJECT_ROOT/.gradle/verified-weartak-plugin-host-services-sdk-release.aar"
rm -f "$HOST_SDK_AAR"
diagnostic=false
if [ "${WEARTAK_SDK_HASH_DIAGNOSTIC:-}" = true ] &&
    [ "${CI:-}" = true ] && [ "${CI_SERVER_HOST:-}" = git.tak.gov ] &&
    [ "${CI_PROJECT_ID:-}" = 6786 ] &&
    [ "${CI_COMMIT_BRANCH:-}" = aegorsuch-weartak-313-ditto-ownership-bridge ] &&
    [ "${CI_JOB_NAME:-}" = temporary_sdk_hash_diagnostic ] &&
    [ "${CI_DEBUG_TRACE:-false}" = false ]; then
    diagnostic=true
    DIAGNOSTIC_DIR="$PROJECT_ROOT/.gradle/sdk-hash-diagnostic"
    mkdir -p "$DIAGNOSTIC_DIR"
    rm -f "$DIAGNOSTIC_DIR/unverified-sdk.aar" "$DIAGNOSTIC_DIR/build-metadata.txt"
fi
if [ -z "${CI_JOB_TOKEN:-}" ]; then
    echo "GitLab CI_JOB_TOKEN is required for the pinned SDK" >&2
    exit 1
fi
unset job_token
job_token=$CI_JOB_TOKEN
unset CI_JOB_TOKEN
WORK_ROOT="$(mktemp -d "$PROJECT_ROOT/.gradle/ci-plugin-sdk.XXXXXX")"
published=false
trap 'unset job_token; if [ "$published" != true ]; then rm -f "$SDK_AAR" "$HOST_SDK_AAR"; fi; rm -rf "$WORK_ROOT"' EXIT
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
HOST_INPUTS="
gradle/libs.versions.toml
weartak-plugin-host-services-sdk
"
echo "Materializing pinned core inputs without job token" >&2
for path in $INPUTS $HOST_INPUTS; do
    git -C "$CORE_ROOT" cat-file -e "$CORE_BUILDER_COMMIT:$path"
done
git -C "$CORE_ROOT" -c core.hooksPath=/dev/null -c core.autocrlf=false \
    checkout "$CORE_BUILDER_COMMIT" -- $INPUTS $HOST_INPUTS

capture_failed_sdk() {
    [ "$diagnostic" = true ] || return 0
    candidate="$CORE_ROOT/.gradle/sdk/35b294158c60-a818af15b332/build/outputs/aar/weartak-plugin-sdk-release.aar"
    [ -f "$candidate" ] || return 0
    cp "$candidate" "$DIAGNOSTIC_DIR/unverified-sdk.aar"
    {
        printf '%s\n' 'Unverified SDK candidate; checksum failure remains enforced.'
        printf '%s\n' "Core source commit: $CORE_BUILDER_COMMIT"
        printf '%s\n' 'SDK source commit: 35b294158c60ab455eb27ad7e69407efc6a6affc'
        printf '%s\n' 'SDK overlay SHA-256: a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6'
        printf 'SDK AAR SHA-256: '
        sha256sum "$DIAGNOSTIC_DIR/unverified-sdk.aar" | awk '{print $1}'
        printf 'Platform: '
        uname -srm
        java_version=$(java -version 2>&1) || java_version=
        java_version=$(printf '%s\n' "$java_version" | sed -n 's/^\(openjdk\|java\) version "\([0-9][0-9._+]*\)".*/\2/p' | head -n 1)
        printf 'Java version: %s\n' "${java_version:-unavailable}"
    } > "$DIAGNOSTIC_DIR/build-metadata.txt"
}

case "$(uname -s)" in
    Linux*)
        SDK_PLATFORM="linux"
        if (cd "$CORE_ROOT" && CI_JOB_TOKEN="$job_token" sh ci/build_plugin_sdk.sh) >&2; then
            :
        else
            capture_failed_sdk
            exit 1
        fi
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

HOST_SDK_ROOT="$CORE_ROOT/weartak-plugin-host-services-sdk"
GRADLE="$GRADLE_USER_HOME/wrapper/dists/gradle-8.14.5-bin/690y85m0j9nfaub7xoiayko8a/gradle-8.14.5/bin/gradle"
[ -x "$GRADLE" ] || { echo "Verified Gradle 8.14.5 launcher is unavailable" >&2; exit 1; }
"$GRADLE" -p "$HOST_SDK_ROOT" assembleRelease --no-daemon --max-workers=2 \
    -Pkotlin.compiler.execution.strategy=in-process --console=plain >&2

PIN="$CORE_ROOT/ci/plugin-sdk.json"
SDK_COMMIT="$(jq -er .commit "$PIN")"
OVERLAY_SHA="$(jq -er .overlay.source_sha256 "$PIN")"
SDK_ID="$(printf '%s' "$SDK_COMMIT" | cut -c1-12)-$(printf '%s' "$OVERLAY_SHA" | cut -c1-12)"
SOURCE_AAR="$CORE_ROOT/.gradle/sdk/$SDK_ID/build/outputs/aar/weartak-plugin-sdk-release.aar"
EXPECTED_SHA="$(jq -er ".release_sha256.$SDK_PLATFORM" "$PIN")"

[ -f "$SOURCE_AAR" ] || { echo "Verified plugin SDK AAR was not produced" >&2; exit 1; }
ACTUAL_SHA="$(sha256sum "$SOURCE_AAR" | awk '{print $1}')"
[ "$ACTUAL_SHA" = "$EXPECTED_SHA" ] || { echo "Unexpected plugin SDK AAR hash" >&2; exit 1; }
HOST_SOURCE_AAR="$HOST_SDK_ROOT/build/outputs/aar/weartak-plugin-host-services-sdk-release.aar"
[ -f "$HOST_SOURCE_AAR" ] || { echo "Pinned host-services SDK AAR was not produced" >&2; exit 1; }
HOST_CLASSES_DIR="$WORK_ROOT/host-sdk-classes"
mkdir -p "$HOST_CLASSES_DIR"
(cd "$HOST_CLASSES_DIR" && jar xf "$HOST_SOURCE_AAR" classes.jar)
HOST_CLASSES_SHA="$(sha256sum "$HOST_CLASSES_DIR/classes.jar" | awk '{print $1}')"
[ "$HOST_CLASSES_SHA" = "b25660ef03cd2b4cfb5e1d530d8ca9f84e64c528e106cfd30da9a4280b718029" ] || {
    echo "Unexpected host-services SDK contract classes" >&2; exit 1;
}
HOST_SOURCE_SHA="$(sha256sum "$HOST_SOURCE_AAR" | awk '{print $1}')"
cp "$SOURCE_AAR" "$SDK_AAR"
cp "$HOST_SOURCE_AAR" "$HOST_SDK_AAR"
SDK_COPIED_SHA="$(sha256sum "$SDK_AAR" | awk '{print $1}')"
HOST_COPIED_SHA="$(sha256sum "$HOST_SDK_AAR" | awk '{print $1}')"
[ "$SDK_COPIED_SHA" = "$EXPECTED_SHA" ] || { echo "Plugin SDK AAR copy checksum mismatch" >&2; exit 1; }
[ "$HOST_COPIED_SHA" = "$HOST_SOURCE_SHA" ] || { echo "Host-services SDK AAR copy checksum mismatch" >&2; exit 1; }
published=true
printf '%s\n' "$SDK_AAR"
