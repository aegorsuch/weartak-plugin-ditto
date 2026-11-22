pluginManagement {
    repositories {
        // CI runners share one egress IP that Maven Central rate-limits (HTTP 429), and Gradle
        // aborts on 429 instead of trying the next repository; prefer TAK.gov Artifactory in CI.
        val takUser = listOf("ARTIFACTORY_CONSUME_USER", "ARTIFACTORY_USER", "TAK_USERNAME")
            .mapNotNull { System.getenv(it) }.firstOrNull { it.isNotBlank() }
        val takPass = listOf("ARTIFACTORY_CONSUME_PASSWORD", "ARTIFACTORY_PASSWORD", "TAK_PASSWORD")
            .mapNotNull { System.getenv(it) }.firstOrNull { it.isNotBlank() }
        if (takUser != null && takPass != null) {
            maven {
                name = "takArtifactory"
                url = uri("https://artifacts.tak.gov/artifactory/maven-release")
                credentials {
                    username = takUser
                    password = takPass
                }
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // CI runners share one egress IP that Maven Central rate-limits (HTTP 429), and Gradle
        // aborts on 429 instead of trying the next repository; prefer TAK.gov Artifactory in CI.
        val takUser = listOf("ARTIFACTORY_CONSUME_USER", "ARTIFACTORY_USER", "TAK_USERNAME")
            .mapNotNull { System.getenv(it) }.firstOrNull { it.isNotBlank() }
        val takPass = listOf("ARTIFACTORY_CONSUME_PASSWORD", "ARTIFACTORY_PASSWORD", "TAK_PASSWORD")
            .mapNotNull { System.getenv(it) }.firstOrNull { it.isNotBlank() }
        if (takUser != null && takPass != null) {
            maven {
                name = "takArtifactory"
                url = uri("https://artifacts.tak.gov/artifactory/maven-release")
                credentials {
                    username = takUser
                    password = takPass
                }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "weartak-plugin-ditto"
include(":app")
