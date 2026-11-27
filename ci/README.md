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
supported ZIP file modes before enforcing the full SDK hash. The core builder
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

The plugin no longer reads or embeds `DITTO_COMMUNITY_IDENTITY` at build time.
The signed job clears this legacy variable before building. Fresh installs require a
locally entered PDL; previously saved community identities remain available.
Settings are stored encrypted and apply on the next host start. Migration remains
inactive. Do not commit a PDL or print one in job logs.

The test job supplies a synthetic identity canary to Gradle and checks the debug APK
entries for it. This detects accidental reintroduction of that input, not all possible
credential exposures. Older signed APKs may contain the previously embedded identity;
their distribution and credential rotation require identity-owner review.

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
