# WearTAK Ditto Plugin

## Purpose and Capabilities

Standalone Wear OS plugin source for the Ditto extraction. When configured with a
locally provisioned PDL and connected to a
compatible authenticated host, it provisions and starts its own Ditto runtime. It
routes PLI, chat, alerts, and marker CoT over `ditto-v1`, with point changes recorded
in plugin-owned storage.

The watch is standalone; the ATAK Companion plugin is not required.

## Status

Not device-validated. The user-selected application ID is `com.weartak.plugin.ditto`.
Release builds are non-debuggable. Local builds without all authorized CI signing
inputs are intentionally unsigned and cannot be installed. Debug builds use the
standard local Android debug key. Host permission grants and device integration remain
unverified; do not use the debug signer for a release trial.
The earlier `com.weartak.plugin.ditto.dev` package is a different Android application
and cannot be updated in place by this package.

The plugin consumes pinned public WearTAK plugin SDK contracts. Startup requires
plugin-only v1 plus Transport v1 and Point v1 controls in authenticated host extras;
older hosts fail closed. The separate package owns encrypted PDL selection and
storage; fresh installs require a PDL entered in plugin settings. Previously saved
COMMUNITY identities remain selectable, but no identity is embedded in the APK.
Identity changes apply on the next host start, while the host controls
whether the runtime runs. Authenticated plugin status exposes only the non-secret
selection mode as Int extra `com.weartak.plugin.ditto.pdlMode.v1` (1 = Community,
2 = Private/custom, 3 = Not configured; absent = unknown) and notifies the registered
host callback when it changes; PDL contents are never exposed. It also exposes Int extra
`com.weartak.plugin.ditto.meshPermissions.v1`, recomputed from Android grants on each
read (1 = granted, 2 = missing and one automatic prompt available, 3 = missing and the
automatic prompt was already used; absent = grants unreadable, so the host must not prompt).
It reports permissions only, not whether the host's Ditto mesh setting is on. With Ditto
mesh enabled and its own screen resumed, the host may start action
`com.weartak.plugin.ditto.action.REQUEST_MESH_PERMISSIONS_V1` (signature-protected,
UI-less) only when the value is 2. The plugin persists the one-shot before prompting, so
duplicate or later launches finish silently; if the marker cannot be saved or Android's
dialog cannot be requested, nothing is consumed. It rearms after all permissions are
granted. The activity returns `RESULT_OK` only when all are granted (otherwise
`RESULT_CANCELED`) with the same extra when known, and the status callback fires on
change. Android's dialog remains the only consent. Int extra `com.weartak.plugin.ditto.runtimeState.v1`
(authenticated, post-init) reports the mesh runtime: 1 = stopped (not started, or host
called `stopPlugin`/`shutdownPlugin`), 2 = starting, 3 = running (routes registered;
peer delivery not proven), 4 = start requested but runtime unavailable/failed, 5 =
uncertain cleanup or runtime state. Requested (2-5) follows host `startPlugin`, not sync
success, so missing Android grants never read as stopped. Ditto 4.14.7 `startSync` does not
reject missing grants; permission-gated transports stay idle until grants change. When the
plugin observes a grant change (prompt result, its screen resuming, or any authenticated host status read, so grants made
in Android Settings are picked up when the host next reads status) it calls
`Ditto.refreshPermissions()` on a current running engine only, serialized behind startup or
cleanup and never restarting sync; a failed refresh fails closed (uncertain cleanup). Changes
notify the host callback asynchronously. The plugin does not import host identity, transfer Ditto
history, or perform a live core/plugin cutover. The host release must remove its
bundled Ditto engine before this plugin runtime is enabled. Earlier ownership,
migration, hydration, and retirement implementations remain inactive.

Host-to-plugin marker create/edit/clear continues over `ditto-v1` CoT. Native Point
subscriptions egress to the host; direct host-to-plugin Point `apply` is unsupported
and returns `REJECTED` without native mutation.

The legacy Tracker endpoint remains disabled and non-exported. It is not part of the
Wear OS plugin-only startup path.

## Point of Contacts

Undocumented.

## Ports Required

The pinned Ditto SDK contributes BLE, location, nearby Wi-Fi, network-state and
multicast permissions. No custom listener or server is declared.

## Equipment Required

Development requires JDK 17, Android SDK platforms 34 and 35, Gradle 8.14.5, and
verified combined WearTAK plugin SDK AAR. A compatible Wear OS
watch is required for eventual device validation.

## Equipment Supported

The manifest requires watch hardware and Android API 30 or later. No watch or host
version has been validated. Release APKs include `armeabi-v7a` and `arm64-v8a`
native libraries for physical ARM watches. Debug APKs also retain `x86` and
`x86_64` libraries for emulator development. Builds still produce a single APK
per variant; CI artifact paths and release signing checks are unchanged.

## Compilation

The SDK AAR is not included. On Windows, the following obtains pinned core build
inputs into a temporary directory and builds the combined SDK. It requires read access to
[TAK.gov core](https://git.tak.gov/core/weartak-core/wearos-tak-civ),
[TAK.gov SDK source](https://git.tak.gov/weartak-plugins/weartak-plugin-sdk), Git, Python 3,
JDK 17, Gradle 8.14.5, Android SDK platforms 34 and 35, and `ANDROID_HOME` pointing to the Android SDK.
Gradle and Maven dependencies may require network access. Configure Git credentials
beforehand; do not put credentials in commands or this repository. Run from this
plugin repository in PowerShell. Install Gradle separately and verify its distribution
against the [published checksum](https://gradle.org/release-checksums/); the wrapper
JAR is not included. The checked-in wrapper scripts require a locally generated wrapper
JAR and are not used in the commands below.

```powershell
$ErrorActionPreference = 'Stop'
function Invoke-CheckedGit {
    & git @args
    if ($LASTEXITCODE -ne 0) { throw 'Git command failed.' }
}
$root = Join-Path $env:TEMP ('wtd-sdk-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
if (Test-Path $root) { throw 'Temporary directory already exists.' }
New-Item -ItemType Directory -Path $root | Out-Null
$env:GIT_TERMINAL_PROMPT = '0'
$commit = '86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3'
Invoke-CheckedGit -C $root init --quiet
Invoke-CheckedGit -C $root remote add origin 'https://git.tak.gov/core/weartak-core/wearos-tak-civ.git'
Invoke-CheckedGit -C $root fetch --quiet --depth=1 origin $commit
if ((& git -C $root rev-parse "$commit^{tree}") -ne 'b73301802e4031ffe5fcae7429775e77a295bb5b') {
    throw 'Unexpected core tree.'
}
$objects = @(
    'ci/build_plugin_sdk.py',
    'ci/plugin-sdk.json',
    'ci/plugin-sdk-transport/.gitattributes',
    'ci/plugin-sdk-transport/overlay-source.sha256',
    'ci/plugin-sdk-transport/transport-v1-overlay.zip'
)
foreach ($object in $objects) { Invoke-CheckedGit -C $root cat-file -e "${commit}:$object" }
Invoke-CheckedGit -c core.autocrlf=false -C $root checkout $commit -- `
    'ci\build_plugin_sdk.py' 'ci\plugin-sdk.json' 'ci\plugin-sdk-transport'
Copy-Item 'ci\plugin-sdk.json' (Join-Path $root 'ci\plugin-sdk.json')
Push-Location $root
try {
    python .\ci\build_plugin_sdk.py
    if ($LASTEXITCODE -ne 0) { throw 'SDK build failed.' }
} finally { Pop-Location }
$aar = Join-Path $root '.gradle\sdk\6f295be6ba52-a818af15b332\build\outputs\aar\weartak-plugin-sdk-release.aar'
if ((Get-FileHash $aar -Algorithm SHA256).Hash -ne '1b3085b77b58b30b253726b0feea427331cbf33fbad99697f210b718c84fde80') {
    throw 'Unexpected SDK AAR hash.'
}
gradle :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease :app:testReleaseUnitTest `
    :app:verifyReleaseSigning `
    --offline --no-daemon --max-workers=2 `
    '-Pkotlin.compiler.execution.strategy=in-process' `
    "-PweartakPluginSdkAar=$aar" --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Plugin build or tests failed.' }
```

The canonical core release signer is pinned to SHA-256
`1579b600cd84e619e76a91c2db6b031938c999bc2aad926b9a51ec2b166d348d`. In the
authorized protected CI environment, the release build consumes these existing
variables: `WEARTAK_RELEASE_KEYSTORE_B64`, `RELEASE_STORE_PASSWORD`,
`RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD`. All must be present; partial
configuration fails. The base64 keystore is written only to a private POSIX
temporary file, cleared from memory after writing, and deleted at build completion.
`:app:verifyReleaseSigning` checks the resulting APK against the pinned certificate;
CI release builds fail if signing inputs are absent or the verifier is not requested.
No secret values or key files belong in this repository.

Without signing inputs, the local release output is
`app/build/outputs/apk/release/app-release-unsigned.apk`. It is explicitly verified
as unsigned and cannot be installed. An installable UI trial still requires the
plugin project’s authorized CI to receive the protected variables, run
`:app:verifyReleaseSigning`, and produce a signer Android accepts as matching the
installed core. The core must also hold `com.weartak.plugin.permission.BIND_PLUGIN`;
the plugin enforces this signature permission on both its service and group activity.
Because another installed plugin may own this shared permission, Ditto declares
visibility for packages advertising `com.weartak.plugin.action.PLUGIN_SERVICE`.
This lets the signer check inspect the permission owner when it also advertises that
service action, without requesting `QUERY_ALL_PACKAGES`.

The [core builder](https://git.tak.gov/core/weartak-core/wearos-tak-civ/-/blob/86710418b3f7cf12168fa81bb5f9a7e7e34e8aa3/ci/build_plugin_sdk.py)
uses this repository's SDK pin, commit `6f295be6ba52fd4e4d67d1cc3813ca22608f087c`, tree
`0a88e7016ba1bce9b2c35c4d6e446cbc615fa630`, overlay archive SHA-256
`a51f54fbfc1c95a9583ac97daeec2f957fb42de87d27a9bbd823597184033ffd`, overlay
inventory SHA-256 `a818af15b3328b817b972e2fe81d9585cb54e9a952a0ec8e13936ee5987ee6a6`,
and the resulting AAR. The plugin also accepts the independently pinned Linux AAR
hash `a0cc27146c4aaba0945dee4c675d4bf6633b3a6a4404b39d4bbb76f080b65e16`.
Both platform hashes were verified in [TAK.gov CI](https://git.tak.gov/weartak-plugins/weartak-plugin-sdk/-/pipelines/1878737).
Use a short temporary path if Windows
AIDL exceeds path limits. The offline plugin command requires cached dependencies;
Robolectric may separately require its Android test runtime cache or network access.
Do not commit the AAR, vendor binaries, credentials, signing keys, Ditto identity, or PDL.

TAK.gov CI runs a debug build and debug/release unit tests on branch,
merge-request, and tag pipelines without production signing credentials. It builds
the combined SDK from pinned core and SDK sources using `CI_JOB_TOKEN`; both projects
must allow this plugin project in their job-token scopes. CI downloads the official Gradle
8.14.5 binary distribution and checks its SHA-256 against the
[Gradle-published checksum](https://services.gradle.org/distributions/gradle-8.14.5-bin.zip.sha256).
It seeds the pinned SDK wrapper's isolated cache with the verified distribution and
uses the same distribution for the plugin build. The signed release-build job runs
only on a protected default-branch push and requires protected
`WEARTAK_RELEASE_KEYSTORE_B64`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and
`RELEASE_KEY_PASSWORD` variables scoped to the `signed-plugin-build` environment.
Keep these variables protected and masked, and do not leave wildcard-scoped copies
inherited by test jobs. It publishes a seven-day, developer-accessible CI artifact
only after `:app:verifyReleaseSigning` accepts the canonical certificate.
It does not create a GitLab release or publish to a mirror. Pipelines other than
protected default-branch pushes do not produce signed APKs. The artifact is not
device-validated. Runtime starts only with the configured plugin-owned PDL and
authenticated plugin-only/Transport/Point host contracts; the host must remove
its bundled engine before enabling plugin startup.

The source starts plugin-owned Ditto only after authenticated initialization and
plugin-only/Transport/Point contract negotiation. Missing PDL or host contracts leave
the route unavailable. Generic CoT callbacks report local channel submission only;
they do not guarantee peer delivery. A previously built artifact may not include
these source changes.

## Developer Notes

The core baseline uses Ditto `4.14.6`; the plugin bundles Ditto `4.14.7` and
`app/src/main/assets/licenses/ditto-binary-license.txt`. Production startup creates
the plugin-owned engine from configured PDL, initializes transport, starts sync, and
registers generic CoT plus point egress. Local restart requires transport worker drain
and proven SDK shutdown; host-retirement or migration receipts are not used. If any
native call or worker shutdown remains uncertain, startup stays fenced.
The SDK-declared mesh and network permissions remain in the merged app manifest.
There is no permission toggle; requests cover only permissions reported missing by
Ditto 4.14.7. Device installation, SDK class loading, permission UX, and
radio behavior remain unverified. Core retains its Ditto runtime until its separate
update removes it.

The SDK-backed factory requires explicit SharedKey provisioning and uses the public
identity-based constructor in Ditto `4.14.7`. Exact parity with core's database and
connect settings remains unverified. Obtain PDLs through a trusted channel; never log
or commit them. The plugin does not read identity or history from the host.

An unwired power policy mirrors core's off-wrist, low-battery, sleep and power-save
suppression, charging and alert overrides, and 60-second alert grace. Its inputs are
explicit: a future watch runtime must obtain current wrist and battery observations,
charging and alert state, sleep and power-save state, the configured threshold and
off-wrist preference, and a monotonic elapsed-realtime clock. As in core, unknown
wrist or battery observations alone do not suppress sync; unavailable required
inputs must not be silently treated as known values. Unlike core, this adapter
rejects battery and threshold values outside 0-100 and invalid elapsed times.
Core obtains wrist, battery, charging, alert and preference state from its own data
repository, which the plugin cannot directly assume it can access. A future plugin
runtime needs authenticated sources or its own permitted watch observations and
settings. Core reads device-idle and power-save from Android's `PowerManager`, plus
optional OEM bedtime settings, and uses `SystemClock.elapsedRealtime()` for the
grace deadline. Re-evaluation at grace expiry also needs a lifecycle-owned timer.
No monitor, sync control, sensor, or recovery timer is connected by this policy.

An unwired transport policy mirrors core's use of the public Wi-Fi Aware feature,
any observed Wi-Fi network for LAN, and validated internet plus configured
endpoints for WebSocket. A future adapter must preserve BLE and other SDK settings,
retain endpoints separately across connectivity changes, and use current trusted
observations: core derives Wi-Fi and validated internet from Android network
capabilities. Wi-Fi Direct is not treated as Wi-Fi Aware. Missing observations
must not be silently treated as known values; no network callback or SDK transport
configuration is connected here. A separate SDK transport-config adapter compiles
against Ditto 4.14.7 and is exercised against a synthetic test double; like the stop
bridge, it is excluded from the APK and cannot start or configure a live runtime.

Local group groundwork stores a single Community/private selection and memberships
in an authenticated encrypted, app-private no-backup file, wrapped by an Android
Keystore AES key. A missing key, invalid file, or failed write fails closed rather
than selecting Community. Group IDs are opaque and independent of display names.
Authenticated host settings expose group names and IDs, not keys.

Hosted settings also declare the Boolean TOGGLE `forwardOutboundCot` (default on), which
Core requires before routing outbound chat, tracked alerts and marker journal records
through Ditto and shows as the Ditto row in Network Preferences. It is stored in
app-private preferences, supports partial patches without changing the group, and reports
`SETTINGS_STORAGE_UNAVAILABLE` if it cannot be saved. After a failed save or rollback, settings
reads fail closed for the rest of the process, including after a rebind. A failed change is never
applied: after a restart, the plugin reports the last value Android saved to disk, so a failed
disable can come back enabled. The host must treat the failed apply as unapplied. It only selects routing; Ditto power,
consent and PLI stay with Core's separate Ditto enable policy. The plugin does not declare
`receiveInboundCot`: former Core never bridged TAK-server or multicast CoT into Ditto.

The signature-permission-protected launcher activity is the Core-style Ditto identity
page (Community/Custom PDL, PDL help, diagnostics). It uses the shared automatic
prompt once, then shows an "Allow Ditto mesh" action while permissions are missing
(opening app settings if Android stops showing its dialog), and links to the private groups page, which provides
watch-local creation,
selection, invitation import and deliberate export. Core currently falls back to
`getLaunchIntentForPackage` when hosted main UI is unavailable; settings capability
flags do not select the activity route. The document picker may be unavailable.
Ditto screens allow screenshots, including identity and group screens. Custom PDL entry
remains masked; screenshots may still expose other visible information.
Invitations contain the group key: export requires a warning and destination choice,
and import warns that the provider can access it. A selected provider may upload it;
use only trusted providers and a trusted transfer channel. Partial exports can also
contain credentials. This plugin provides no transfer channel or invitation
authentication. The binary invitation is exactly 52 bytes: ASCII `WTG1`, a 16-byte
opaque group ID, and a 32-byte group data key. Names are entered locally.
Invitations and group keys are separate from, and do not replace, community PDL
credentials. Version-2 and version-3 local state is upgraded on open, preserving
memberships and counters; older or invalid formats fail closed.

An unwired AES-GCM envelope encrypts synthetic chat, location and map documents
using the separate 256-bit group data key. It authenticates format, group ID,
sender ID and content kind, and contains no native public document fields.
Local chat, track/location, mapitem, and alert encoding boundaries emit native
documents only for Community and authenticated envelopes only for a private
selection; encoding or encryption errors never fall back to Community.
Prepared output carries a persisted selection generation and scope; release is
single-use and rejected after any selection change, including switching away and
back. Per-group memberships and sender counters remain stored separately, so
local users can switch groups after use. This only fences prepared local encoder
output: no runtime dispatcher or pending delivery state is connected.

Each installation derives a sender-specific encryption key and counts envelope
attempts before output, with a per-sender 100,000-envelope limit and a 1,000,000
wrapping-key storage-write limit. Counters are retained per membership across local
group switches. Nonces are random 96-bit
values, so collisions remain possible. Accounting is not rollback-resistant:
restoring an older encrypted state or losing a recent filesystem update can defeat
the limits. A member can also create other sender IDs. These limits are not a
production nonce-safety guarantee. Local tests use synthetic keys and do not verify
Android Keystore, filesystem crash durability or a real host/device.

Encrypted local state version 4 also supports a group-scoped replay watermark
journal capped at 8,192 records. Watermarks persist a caller-supplied 64-hex
peer/UID key, timestamp, retention bound, and document fingerprint; ephemeral
seen/expiry state is intentionally not persisted, preserving core's non-chat replay
rehydration behavior after restart. Admission tokens are bound to the selected
group, selection generation and live store instance. Superseded admissions cannot
overwrite newer watermarks. Recording is explicit and persists only after the
caller reports successful local ingress; storage failures fail closed. At capacity,
expired records can be pruned; a full unexpired journal rejects the new record
without consuming its admission. The encrypted file is capped at 2 MiB.
This API has no receiver caller and cannot establish delivery.

The plugin runtime uses the COMMUNITY profile for live CoT/chat/alert traffic and
its local point ledger. Private-group transport, receiver, replay journal, cache,
outbox, and member-level delivery are not wired. No local encoding or decryption
marks data as delivered.
Existing public encoders remain independently callable and must be gated by the
eventual dispatcher before runtime activation; pending state must be isolated or
group switching rejected. Encrypted state has no rollback protection. Encryption
does not hide peers, traffic metadata or group IDs, prevent replay or member
impersonation, or provide per-member revocation. TAK, SITX, multicast and
Companion routes remain independent and are not disabled or made private by this
plugin selection.

The active v2 Ditto-to-CoT decoders validate and convert PLI, marker, emergency,
and native/extended chat documents. They reject malformed, oversized, and sensitive
enrollment payloads. The active COMMUNITY runtime writes outbound chat and alerts
through the existing v2 document model; neither path transfers host identity or
provisions from host state.
It rejects ambiguous structure, malformed or oversized XML, and sensitive
enrollment commands, including in envelope fields. Extended chat also rejects
conflicting callsign or parent values between its envelope and detail; core does
not check those two fields. A separate, unwired chat
freshness check rejects events more than five minutes in the future and drops
events stale at or before caller-supplied current time. Decoding alone does not
perform that check. Unlike core's implicit clock assumption, the check requires
a positive, representable current time and a valid chat TTL. Unwired replay
comparison and chat retention calculations mirror core's decisions and query
strings but do not deliver, subscribe, or evict. The encrypted group journal
persists caller-recorded successful ingress, but is not connected to a receiver
or subscription. It rejects invalid watermark or clock inputs rather than
assuming trusted state. As in core, a persistence failure after delivery can
still cause redelivery. Safe integration requires an explicit delivery and
durable-storage contract. Retention also requires persisted attempt ordering and
exclusive subscription ownership before SDK eviction.
Recipient delivery, peer delivery, and end-to-end interoperability are not guaranteed.
The mapitem/alert model validates the common v2/CoT envelope and supported types.
Marker upserts and clears use the plugin's local owner ledger and retain pending
tombstones. Returned documents contain sensitive data and must not be logged.
Isolated point ledgers preserve owner/revision watermarks and pending tombstones;
point ingress accepts only decoded, validated point objects.
The active COMMUNITY runtime connects its local point ledger; it does not migrate
records from core. Shared-key writer ownership is an application rule, not a
cryptographic signature. Local ledger changes expose a coroutine state flow and
generation counter. A recorded native attempt with an unknown outcome
blocks further same-point writes rather than retrying blindly. Legacy pending
records without local pre-dispatch provenance are also fenced. Imported
pre-dispatch claims remain inactive. Cancellation does not prove that an in-flight
write stopped. Each ledger requires an exclusively owned preferences file and a
single active instance; core ledger migration is not part of this release path.
Local point documents are stored in private app preferences, not encrypted by
these classes; future integration must assess storage and deletion requirements.
An unwired track publication gate mirrors core's heartbeat, movement and
meaningful-change decisions. The host must provide privacy-filtered identity,
physiology, fresh valid location and a monotonic clock, and serialize gate checks
with confirmed writes. The gate neither publishes nor provides permission,
freshness, ownership-handoff, or delivery guarantees.
Unlike core's internal gate, this isolated entry point rejects invalid coordinates
and negative elapsed time, snapshots the identity list after acknowledgement,
and redacts sample diagnostics instead of displaying track inputs.
An unwired native track encoder and expiry helper reproduce core's document
aliases, location defaults, old-fix marker, and expiry timestamp updates. The
caller must supply already-filtered, mutually consistent identity, full CoT
detail, timestamps, location, and stale policy. Encoding does not verify
permission, freshness, delivery, or ownership. Unlike core's trusted internal
builder, this encoder rejects invalid identity or timestamps, non-finite
coordinates, altitude or speed, infinite CE/LE, malformed or oversized detail
or final CoT, and sensitive enrollment commands. Null or NaN CE/LE use core's sentinel.
It requires a closing `</detail>` tag and no preexisting
`weartak_location` element. Marker insertion targets the closing root rather
than replacing matching text inside comments or CDATA. Expiry is a shallow copy
of a trusted track and requires a caller-supplied valid current time. Neither
helper constructs host-owned detail or migrates/publishes tracks. Unlike core,
expiry rejects zero, negative, and unrepresentable timestamps.
The host must remove its bundled Ditto engine before enabling the plugin runtime,
preventing duplicate core/plugin publication.

The separate Android package does not inherit core's permission grants or DataStore
configuration. Provisioning is plugin-owned and requires configured PDL; no placeholder
credentials or default PDL are provided. Host permission grants, lifecycle ordering,
and device behavior still need validation.

The service action and signature-level bind permission follow the
[WearTAK plugin template](https://git.tak.gov/weartak-plugins/weartak-plugin-template)
at commit `a4af9f1b9bd015310743a6b0aef4bb0b24d65bf6`. A host connection alone does not mean Ditto is available. Runtime status remains
unavailable until authenticated host negotiation and plugin startup complete.

Initialization checks the Binder caller UID against the claimed UID and package,
requires that package to hold the bind permission and share the plugin's signing
identity, and checks that the permission itself is signature-protected and defined
by a package with that signing identity. Subsequent calls recheck the authenticated
UID, package, permission and signature. Before initialization only inert getters
and callback registration by a similarly trusted caller are accepted; the callback
is not retained. Unbind or service destruction invalidates the old Binder handle.
An unbind on any distinct binding intent may invalidate other clients' handles;
they must reconnect. There is no package allowlist: any same-signing-identity package
with the permission is trusted, and packages sharing a UID cannot be distinguished
as Binder callers. These checks do not prove host process identity, exclusive
ownership, provisioning, or shutdown. Android package visibility, permission grants, activity launch and picker behavior,
signing lineage, real host handshake order and reconnect behavior need device
validation; different debug/production keys can prevent launch, binding or initialization.
Plugin-only startup links host control, transport and point Binder endpoints to death.
Death of any endpoint fences callbacks and closes the local runtime; the host must
reinitialize after cleanup succeeds. This lifecycle does not establish a cross-app
ownership lease or prove shutdown of the host's bundled engine, so the host must remove
that engine before enabling plugin startup.
The coordinating core session verified current `PluginConnection.initialize` ordering:
`getPluginInfo`, `getApiVersion`, `initializePluginV2` or `initializePluginV3`
(with the host package and process UID), `registerHostCallback`, `startPlugin`,
host-side `activateBinding`, then `settingsCoordinator.onPluginConnected`. The
corresponding plugin-call sequence is covered by synthetic tests; the host-side
steps and device interoperability are not verified by those tests.

## License

Original project code is licensed under GPL-3.0-or-later; see [LICENSE](LICENSE).
The document decoders and encoders, replay and retention policies, XML helpers,
point ledgers, track gate, retry job, and lifecycle stop ordering are adapted from WearTAK core at commit
`00290203f9a6bb09870c53f2cdac0e110ed88125` and are GPL-3.0-only. Their source
files identify that license; the combined work must respect those terms.
The Gradle wrapper scripts come from the template and retain their Apache-2.0 notices;
the wrapper JAR is not included.
Kotlin coroutines are Apache-2.0 licensed; the license is included in
`app/src/main/assets/licenses/apache-2.0.txt`.
The externally built WearTAK SDK and Ditto SDK retain their own terms; this repository
does not grant redistribution rights for them. The
[Ditto Binary License](https://www.ditto.com/sdk-license) is reproduced in
`app/src/main/assets/licenses/ditto-binary-license.txt`. The user confirmed the
separate plugin agreement and GPL compatibility; written terms were not independently
reviewed. Preserve all applicable third-party notices before distributing any future
build.
