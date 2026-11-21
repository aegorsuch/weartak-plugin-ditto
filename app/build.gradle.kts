import java.io.File
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import java.util.zip.ZipFile
import org.gradle.BuildAdapter
import org.gradle.BuildResult
import com.weartak.version.WearVersion

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseSigningVariableNames = listOf(
    "WEARTAK_RELEASE_KEYSTORE_B64",
    "RELEASE_STORE_PASSWORD",
    "RELEASE_KEY_ALIAS",
    "RELEASE_KEY_PASSWORD",
)
val releaseSigningVariables = releaseSigningVariableNames.associateWith {
    providers.environmentVariable(it)
}
val presentReleaseSigningVariables = releaseSigningVariables.filterValues { it.isPresent }
if (presentReleaseSigningVariables.isNotEmpty() &&
    presentReleaseSigningVariables.size != releaseSigningVariableNames.size
) {
    throw GradleException("Incomplete release signing inputs; configure all required CI variables.")
}
val releaseSigningConfigured = presentReleaseSigningVariables.size == releaseSigningVariableNames.size
val releaseBuildRequested = gradle.startParameter.taskNames.any {
    it.substringAfterLast(':') in setOf(
        "assembleRelease",
        "packageRelease",
        "bundleRelease",
        "installRelease",
        "verifyReleaseSigning",
        "assemble",
        "build",
    )
}
val releaseVerificationRequested = gradle.startParameter.taskNames.any {
    it.substringAfterLast(':') == "verifyReleaseSigning"
}
if (providers.environmentVariable("CI").isPresent && releaseBuildRequested) {
    if (!releaseSigningConfigured) {
        throw GradleException("Release signing inputs are required for CI release builds.")
    }
    if (!releaseVerificationRequested) {
        throw GradleException("CI release builds must request verifyReleaseSigning.")
    }
}

val wearVersion = WearVersion.resolve(rootDir.toPath(), System.getenv(), releaseSigningConfigured)

val communityPdl = providers.environmentVariable("DITTO_COMMUNITY_IDENTITY").orNull
    ?.trim()
    ?.filterNot { it == ' ' || it == '\t' || it == '\r' || it == '\n' }
    .orEmpty()
if (providers.environmentVariable("CI").isPresent && releaseBuildRequested && communityPdl.isEmpty()) {
    throw GradleException("DITTO_COMMUNITY_IDENTITY is required for CI release builds.")
}
if (communityPdl.isNotEmpty() &&
    (communityPdl.length > 65535 || !communityPdl.matches(Regex("[A-Za-z0-9_-]+={0,2}")) ||
        communityPdl.length % 4 == 1 || ('=' in communityPdl && communityPdl.length % 4 != 0))
) {
    throw GradleException("DITTO_COMMUNITY_IDENTITY has invalid encoding.")
}

val sdkPath = providers.gradleProperty("weartakPluginSdkAar").orNull
    ?: throw GradleException("Set -PweartakPluginSdkAar to the verified combined WearTAK SDK AAR.")
val sdkFile = file(sdkPath)
if (!File(sdkPath).isAbsolute || !sdkFile.isFile) {
    throw GradleException("weartakPluginSdkAar must be an absolute path to an existing file.")
}
val sdkDigest = MessageDigest.getInstance("SHA-256")
sdkFile.inputStream().use { input ->
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        sdkDigest.update(buffer, 0, count)
    }
}
val sdkHash = sdkDigest.digest().joinToString("") { "%02x".format(it) }
val approvedSdkHashes = setOf(
    "62773d58329e5e86fbf74354aa90244bf0718e9901ff40cc2e6be62a5dbaecf7",
    "c593f20d0a8a4959f56dd4b37ccf207757e2bd75c31f6754ff4a2d1de1760051",
)
if (sdkHash !in approvedSdkHashes) {
    throw GradleException("WearTAK SDK AAR does not match the pinned combined SDK hash.")
}

val hostServicesSdkPath = providers.gradleProperty("weartakHostServicesSdkAar").orNull
    ?: throw GradleException("Set -PweartakHostServicesSdkAar to the verified host-services SDK AAR.")
val hostServicesSdkFile = file(hostServicesSdkPath)
if (!File(hostServicesSdkPath).isAbsolute || !hostServicesSdkFile.isFile) {
    throw GradleException("weartakHostServicesSdkAar must be an absolute path to an existing file.")
}
val approvedHostServicesSdkEntryHashes = mapOf(
    "AndroidManifest.xml" to "2a76559914cc535daaa2f9f486351ff47f1436f5d2f11c86fc9c2985957d8caf",
    "R.txt" to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
    "classes.jar" to "b25660ef03cd2b4cfb5e1d530d8ca9f84e64c528e106cfd30da9a4280b718029",
    "proguard.txt" to "0834f3b925448c7fca332d58dd50cbf73e30ba0199bfce3dd39a638a88f6b05d",
    "META-INF/com/android/build/gradle/aar-metadata.properties" to
        "9cc8517bbdf06d879f57a2cfd6f8c6914e48800d443421cd850971945f98e7b2",
)
ZipFile(hostServicesSdkFile).use { archive ->
    val archiveEntries = archive.entries().asSequence()
        .filterNot { it.isDirectory }
        .toList()
    if (archiveEntries.size != approvedHostServicesSdkEntryHashes.size) {
        throw GradleException("Host-services SDK AAR contains unexpected entries.")
    }
    val actualEntries = archiveEntries
        .associate { entry ->
            val digest = MessageDigest.getInstance("SHA-256")
            archive.getInputStream(entry).use { input ->
                if (entry.name == "AndroidManifest.xml" || entry.name == "proguard.txt") {
                    val canonicalText = input.readBytes().toString(Charsets.UTF_8)
                        .replace("\r\n", "\n")
                        .replace("\r", "\n")
                    digest.update(canonicalText.toByteArray(Charsets.UTF_8))
                } else {
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
            }
            entry.name to digest.digest().joinToString("") { "%02x".format(it) }
        }
    if (actualEntries != approvedHostServicesSdkEntryHashes) {
        val differences = (actualEntries.keys + approvedHostServicesSdkEntryHashes.keys)
            .distinct()
            .sorted()
            .filter { actualEntries[it] != approvedHostServicesSdkEntryHashes[it] }
            .joinToString { name ->
                val actual = actualEntries[name] ?: "missing"
                val expected = approvedHostServicesSdkEntryHashes[name] ?: "absent"
                "$name=$actual (expected $expected)"
            }
        throw GradleException(
            "Host-services SDK AAR contents do not match the pinned core contract build: $differences",
        )
    }
}

val releaseKeystoreFile = if (releaseSigningConfigured) {
    val encoded = releaseSigningVariables.getValue("WEARTAK_RELEASE_KEYSTORE_B64").get()
    val keystoreBytes = try {
        Base64.getDecoder().decode(encoded.filterNot { it.isWhitespace() })
    } catch (_: IllegalArgumentException) {
        throw GradleException("WEARTAK_RELEASE_KEYSTORE_B64 is not valid base64.")
    }
    if (keystoreBytes.isEmpty()) {
        keystoreBytes.fill(0)
        throw GradleException("WEARTAK_RELEASE_KEYSTORE_B64 is empty.")
    }
    var temporaryKeystore: java.nio.file.Path? = null
    var ready = false
    try {
        val path = Files.createTempFile("weartak-plugin-release-", ".jks")
        temporaryKeystore = path
        if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) == null) {
            throw GradleException("Release signing requires a private POSIX temporary directory.")
        }
        Files.setPosixFilePermissions(
            path,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
        Files.write(
            path,
            keystoreBytes,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
        )
        ready = true
    } finally {
        keystoreBytes.fill(0)
        if (!ready) temporaryKeystore?.let { Files.deleteIfExists(it) }
    }
    val signingFile = requireNotNull(temporaryKeystore)
    gradle.addBuildListener(object : BuildAdapter() {
        @Suppress("OVERRIDE_DEPRECATION")
        override fun buildFinished(result: BuildResult) {
            Files.deleteIfExists(signingFile)
        }
    })
    signingFile.toFile()
} else {
    null
}

val wearTakReleaseSignerSha256 = "1579b600cd84e619e76a91c2db6b031938c999bc2aad926b9a51ec2b166d348d"

android {
    namespace = "com.weartak.plugin.ditto"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.weartak.plugin.ditto"
        minSdk = 30
        targetSdk = 34
        versionCode = wearVersion.code
        versionName = wearVersion.name
        buildConfigField("String", "DITTO_COMMUNITY_IDENTITY", "\"$communityPdl\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        buildConfig = true
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    signingConfigs {
        if (releaseSigningConfigured) {
            create("wearTakRelease") {
                storeFile = releaseKeystoreFile
                storePassword = releaseSigningVariables.getValue("RELEASE_STORE_PASSWORD").get()
                keyAlias = releaseSigningVariables.getValue("RELEASE_KEY_ALIAS").get()
                keyPassword = releaseSigningVariables.getValue("RELEASE_KEY_PASSWORD").get()
            }
        }
    }
    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = false
            ndk {
                abiFilters += listOf("armeabi-v7a", "arm64-v8a")
            }
            signingConfig = if (releaseSigningConfigured) {
                signingConfigs.getByName("wearTakRelease")
            } else {
                null
            }
        }
    }
}

val compileDittoTestFake by tasks.registering(JavaCompile::class) {
    source(fileTree("src/sdkAdapterTestFake/java") { include("**/*.java") })
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("classes/dittoTestFake"))
    options.release.set(17)
}

val dittoTestFakeJar by tasks.registering(Jar::class) {
    from(compileDittoTestFake)
    archiveFileName.set("synthetic-ditto-test-fake.jar")
    destinationDirectory.set(layout.buildDirectory.dir("sdkAdapterTestFake"))
}

dependencies {
    implementation(files(sdkFile))
    implementation(files(hostServicesSdkFile))
    implementation("live.ditto:ditto:4.14.7")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testCompileOnly("live.ditto:ditto:4.14.7")
    testRuntimeOnly(files(dittoTestFakeJar))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.robolectric:robolectric:4.13")
}

configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath")) {
        exclude(group = "live.ditto", module = "ditto")
    }
}

val cleanupReleaseSigningInput = tasks.register("cleanupReleaseSigningInput") {
    doLast {
        releaseKeystoreFile?.let { Files.deleteIfExists(it.toPath()) }
    }
}

tasks.configureEach {
    if (name == "packageRelease") {
        finalizedBy(cleanupReleaseSigningInput)
    }
}

tasks.register("verifyReleaseSigning") {
    dependsOn("assembleRelease")

    doLast {
        val releaseApkDirectory = layout.buildDirectory.dir("outputs/apk/release").get().asFile
        val expectedApkName = if (releaseSigningConfigured) "app-release.apk" else "app-release-unsigned.apk"
        val releaseApks = releaseApkDirectory.listFiles()
            .orEmpty()
            .filter { it.extension.equals("apk", ignoreCase = true) }
        val releaseApk = releaseApks.singleOrNull { it.name == expectedApkName }
            ?: throw GradleException("Expected exactly one $expectedApkName release artifact.")

        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val apksignerName = if (windows) "apksigner.bat" else "apksigner"
        val apksigner = androidComponents.sdkComponents.sdkDirectory.get().asFile
            .resolve("build-tools")
            .listFiles()
            .orEmpty()
            .sortedByDescending { it.name }
            .map { it.resolve(apksignerName) }
            .firstOrNull { it.isFile }
            ?: throw GradleException("Android build-tools apksigner is unavailable.")

        val command = mutableListOf<String>()
        if (windows) command.addAll(listOf("cmd.exe", "/c", apksigner.absolutePath))
        else command.add(apksigner.absolutePath)
        command.addAll(listOf("verify", "--print-certs", releaseApk.absolutePath))
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = exec {
            commandLine(command)
            standardOutput = stdout
            errorOutput = stderr
            isIgnoreExitValue = true
        }
        val diagnostics = stdout.toString("UTF-8") + stderr.toString("UTF-8")
        if (releaseSigningConfigured) {
            if (result.exitValue != 0) {
                throw GradleException("Release APK signature verification failed.")
            }
            val signers = Regex("Signer #\\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})")
                .findAll(diagnostics)
                .map { it.groupValues[1].lowercase() }
                .toList()
            if (signers != listOf(wearTakReleaseSignerSha256)) {
                throw GradleException("Release APK signer does not match the pinned WearTAK signer.")
            }
            logger.lifecycle("Release APK signer matches pinned WearTAK certificate.")
        } else {
            if (result.exitValue == 0 || !diagnostics.contains("DOES NOT VERIFY", ignoreCase = true)) {
                throw GradleException("Release APK was not confirmed unsigned.")
            }
            logger.lifecycle("Release APK is explicitly unsigned; no signing inputs were provided.")
        }
    }
}
