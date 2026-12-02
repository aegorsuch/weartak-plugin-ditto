# Canonical WearTAK version

`prepare_wear_version.sh` authenticates a fresh fetch of
[`core/weartak-core/wearos-tak-civ`, project 6739](https://git.tak.gov/core/weartak-core/wearos-tak-civ)
at `refs/heads/main` with `CI_JOB_TOKEN`. It reads root
`wear-version.properties` (`versionName`, `baseVersionCode`) from that commit.
The existing core job-token access must permit this fetch; no credentials or
allowlist settings are changed here. Missing access, missing canonical file,
malformed values, or any mismatch fails the job.

Forwarded `WEARTAK_VERSION_NAME`, `WEARTAK_BASE_VERSION_CODE`,
`WEARTAK_VERSION_SOURCE_PROJECT_ID`, and `WEARTAK_VERSION_SOURCE_SHA` are
assertions, not canonical inputs. All four must match the fetched main commit.
Delayed triggers whose source SHA is no longer main's head fail closed and need
a fresh host pipeline. Pipeline-source strings and forwarded variables do not
authenticate an upstream pipeline.

The generated `.gradle/wear-version.properties` is private job workspace input,
not a downloadable artifact or user-configurable version override. Each CI job
deletes any previous copy before authenticating the source. Gradle validates the
canonical values again. CI and builds with production signing inputs never use
the unsigned local fallback (`5.9.0-dev`, code `5900000`).

CI version names use `<host version>-p<IID>+<first eight plugin SHA characters>`,
for example `5.9.0-p42+abcdef01`. Codes use `baseVersionCode * 10000 + IID`,
for example `5900042`. IID must be 1 through 9999; larger IIDs require an
explicit versioning migration, never wraparound. Codes above Android's
2100000000 limit are rejected. The IID always belongs to this plugin project,
not the host pipeline.

Run focused, SDK-independent checks with JDK 17:

```sh
sh ci/test_wear_version.sh
```

PowerShell equivalent:

```powershell
javac -d .gradle\version-tests buildSrc\src\main\java\com\weartak\version\WearVersion.java ci\WearVersionTest.java
if ($LASTEXITCODE -eq 0) { java -cp .gradle\version-tests WearVersionTest }
```

## Pinned plugin SDK

`prepare_pinned_plugin_sdk.sh` fetches core commit
`86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3`, verifies its tree, and builds
the combined SDK using this repository's `plugin-sdk.json` pin. The core builder
verifies the SDK source tree, overlay and platform AAR hash. On Linux it normalizes
supported ZIP file modes before enforcing the full SDK hash. The current pin is
qualified on Linux only; Windows preparation and Gradle builds fail until a Windows
hash for this exact SDK and overlay is independently qualified. The core builder
restricts the job token to the SDK fetch and clears it before SDK checkout and
Gradle; this wrapper also keeps it out of core checkout. Failed preparation removes
the output and temporary inputs. The separate host-services AAR must not be added:
its ownership classes are included in the combined SDK.

Run the isolated transition checks with a verified SDK AAR:

```sh
sh ci/test_sdk_transition_fake.sh /absolute/path/to/sdk.aar
```

These checks use synthetic credentials and do not establish live CI access.

## Release readiness

The protected signed build requires `DITTO_COMMUNITY_IDENTITY`, matching core's
Community PDL input. The signed job consumes it as a GitLab CI environment
variable, checks that it is present, and embeds it in `BuildConfig` and the APK.
The plugin runtime uses this plugin-owned PDL; it does not read identity from the
host. Anyone with the APK can recover the embedded value, so masking protects logs
and CI configuration only, not the credential from APK recipients. Configure the
variable as protected and masked in project/group CI settings. Authorized
metadata-only verification confirmed the plugin project variable is present, protected,
masked, raw, and scoped to `*`; the value was never printed, committed, or persisted
to files. The protected-main signed build runs after merge and must still verify
that the configured input is consumed successfully before any signed artifact is
treated as release-ready.
Unsigned CI tests clear the variable before building. Users can select the embedded
COMMUNITY PDL or enter a custom PDL in plugin settings; settings are stored encrypted
and apply on the next host start. Migration remains inactive. Do not commit the value
or print it in job logs.

The authenticated Ditto PDL V1 endpoint can queue a custom selection without
starting mesh only while the registered host lifecycle owns a proven
never-admitted runtime. Binding/start generation changes revoke queued saves;
admitted writes serialize against lifecycle start. Session death/close fences
further writes, while a process-wide slot blocks overlapping operations until
the admitted worker returns. Caller timeout is not cancellation. Successful
readback returns `SAVED_PENDING_ACTIVATION`, never `APPLIED`; ambiguous writes
return `UNCERTAIN`. Missing ownership rejects without a settings write.
Previously admitted native runtimes and preactivation remain unsupported.
The Wear OS host package is `com.weartak.wearos`, authenticated with the existing
pinned WearTAK release signer and exclusive UID ownership. The former
`com.aitech.weartak_civ` package is not authorized. The plugin application ID
remains `com.weartak.plugin.ditto`; signature permissions are still required.

The protected-main signed build is a post-merge release/install gate, not a prerequisite
for merging the source change. It must confirm the merged source SHA, canonical version,
signer, and ARMv7 native libraries before artifact delivery or device testing. The
current TAK.gov default is `main`.
Existing signing checks and protected default-branch restrictions remain required.
There is no release or mirror publisher: the signed job only retains expiring CI
artifacts. CI scripts do not change project settings, token allowlists, credentials,
or publishing configuration.

Downstream pipelines currently run unsigned build/tests only. Signing remains
limited to protected default-branch pushes until an independently verified upstream
identity proof is available; matching canonical values alone does not authorize
downstream production signing.
