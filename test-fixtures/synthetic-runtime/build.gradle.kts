import java.security.MessageDigest

plugins {
    id("com.android.application") version "8.7.2"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

val sdkPath = providers.gradleProperty("weartakPluginSdkAar").orNull
    ?: error("Set weartakPluginSdkAar to the verified combined SDK AAR")
require(file(sdkPath).isAbsolute && file(sdkPath).isFile)
val sdkHash = MessageDigest.getInstance("SHA-256").digest(file(sdkPath).readBytes())
    .joinToString("") { "%02x".format(it) }
require(sdkHash in setOf(
    "62773d58329e5e86fbf74354aa90244bf0718e9901ff40cc2e6be62a5dbaecf7",
    "c593f20d0a8a4959f56dd4b37ccf207757e2bd75c31f6754ff4a2d1de1760051",
)) { "WearTAK SDK AAR does not match the pinned combined SDK" }

android {
    namespace = "com.weartak.plugin.ditto.syntheticfixture"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.weartak.plugin.ditto.syntheticfixture"
        minSdk = 30
        targetSdk = 34
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

kotlin.sourceSets["main"].kotlin {
    srcDir("../../app/src/main/java")
    include("com/weartak/plugin/ditto/syntheticfixture/**")
    include("com/weartak/plugin/ditto/TrackerDittoOwnership.kt")
    include("com/weartak/plugin/ditto/DittoRuntimeBinder.kt")
    include("com/weartak/plugin/ditto/GuardedRuntime.kt")
    include("com/weartak/plugin/ditto/DurableRecoveryFence.kt")
    include("com/weartak/plugin/ditto/group/PrivateGroups.kt")
    include("com/weartak/plugin/ditto/document/DittoCotXml.kt")
    include("com/weartak/plugin/ditto/document/DittoCotDocument.kt")
    include("com/weartak/plugin/ditto/document/DittoChatDocument.kt")
    include("com/weartak/plugin/ditto/document/DittoMapDocument.kt")
    include("com/weartak/plugin/ditto/document/DittoPliTransport.kt")
    include("com/weartak/plugin/ditto/document/DittoReplayPolicy.kt")
    include("com/weartak/plugin/ditto/document/DittoTrackDocument.kt")
    include("com/weartak/plugin/ditto/document/DittoTrackWriter.kt")
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.enable = false }
}

val compileDittoTestFake by tasks.registering(JavaCompile::class) {
    source(fileTree("../../app/src/sdkAdapterTestFake/java") { include("**/*.java") })
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("classes/dittoTestFake"))
    options.release.set(17)
}
val dittoTestFakeJar by tasks.registering(Jar::class) {
    from(compileDittoTestFake)
    archiveFileName.set("synthetic-ditto-test-fake.jar")
}

dependencies {
    implementation(files(sdkPath))
    implementation("live.ditto:ditto:4.14.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testRuntimeOnly(files(dittoTestFakeJar))
}

configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath")) exclude(group = "live.ditto", module = "ditto")
}
