import java.util.Properties

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven {
            setUrl("https://a8c-libs.s3.amazonaws.com/android")
            content {
                includeGroup("com.automattic.android")
                includeGroup("com.automattic.android.measure-builds")
            }
        }
    }
}

plugins {
    id("com.gradle.develocity").version("4.5.0")
    id("com.gradle.common-custom-user-data-gradle-plugin").version("2.4.0")
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            setUrl("https://a8c-libs.s3.amazonaws.com/android")
            content {
                includeGroup("com.automattic")
                includeGroup("com.automattic.tracks")
                includeGroupByRegex("org.wordpress.*")
            }
        }
        maven { setUrl("https://jitpack.io") }
        maven {
            // Prebuilt Pocket Casts client libraries, such as Playback (https://github.com/Automattic/pocket-casts-client-dependencies).
            // Pinned to the commit that published the version in libs.versions.toml, so the artifacts can't change underneath us.
            setUrl("https://raw.githubusercontent.com/Automattic/pocket-casts-client-dependencies/08483e6cb80852b84e1330dfd5374e8898be2b30/android/maven")
            content {
                includeGroup("com.automattic.pocketcasts")
            }
        }
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "pocket-casts-android"

include(":app")

// Auris ships the phone app only: the automotive, tv and wear module sources
// stay in the tree for upstream merges but are not part of this build.

// features
include(":modules:features:account")
include(":modules:features:ads")
include(":modules:features:appreview")
include(":modules:features:cartheme")
include(":modules:features:chat")
include(":modules:features:discover")
include(":modules:features:endofyear")
include(":modules:features:engage")
include(":modules:features:filters")
include(":modules:features:navigation")
include(":modules:features:player")
include(":modules:features:podcasts")
include(":modules:features:profile")
include(":modules:features:search")
include(":modules:features:settings")
include(":modules:features:shared")
include(":modules:features:reimagine")
include(":modules:features:referrals")
include(":modules:features:taskerplugin")
include(":modules:features:transcripts")
include(":modules:features:widgets")

// services
include(":modules:services:analytics")
include(":modules:services:analytics:testing")
include(":modules:services:compose")
include(":modules:services:coroutines")
include(":modules:services:crashlogging")
include(":modules:services:deeplink")
include(":modules:services:fingerprint")
include(":modules:services:images")
include(":modules:services:localization")
include(":modules:services:media-noop")
include(":modules:services:model")
include(":modules:services:payment")
include(":modules:services:preferences")
include(":modules:services:protobuf")
include(":modules:services:qr")
include(":modules:services:repositories")
include(":modules:services:sharing")
include(":modules:services:servers")
include(":modules:services:ui")
include(":modules:services:utils")
include(":modules:services:views")
include(":modules:services:voice")
include(":modules:services:sharedtest")

val decryptedSecretsDir = File(System.getProperty("user.home"), ".configure/pocket-casts-android/secrets")
val secretsFile = File(decryptedSecretsDir, "secret.properties")
val secretProperties = loadPropertiesFromFile(secretsFile)
// Build-time secrets reach the build through dependencies.gradle.kts, which copies the keys it
// needs from secret.properties into the root project's extra properties; subproject findProperty
// sees those. The release lanes (auris-release-aab.sh, auris-release-apk) write this file from
// AURIS_SECRET_PROPERTIES — signingKeyStoreFile pointing at the keystore they stage, plus the
// sentry keys — and fail-fast-gate on the Sentry keys, so the root extras (storeFile included)
// carry exactly what the lane verified.
gradle.extra["isCi"] = System.getenv("CI")?.toBoolean() ?: false
gradle.extra["decryptedSecretsDir"] = decryptedSecretsDir
gradle.extra["develocityToken"] = secretProperties.getProperty("develocityToken")
gradle.extra["measureBuildsEnabled"] = secretProperties.getProperty("measureBuildsEnabled")

apply(from = File("./config/gradle/gradle_build_scan.gradle"))

// No remote build cache, CI or local. The CI branch used to point at Automattic's internal cache
// node (10.0.2.214:5071), which this build cannot reach: every hosted step logged a
// NoHttpResponseException against it and Gradle then disabled the remote cache for the rest of
// the build, so it never served a task here. The release lane worked around it by appending a
// disabling block to this file. The local build cache -- the one that actually serves repeated
// tasks -- stays on: gradle.properties sets org.gradle.caching=true, and nothing here needs to
// change that.

private fun loadPropertiesFromFile(file: File): Properties {
    val properties = Properties()
    if (file.exists()) {
        file.inputStream().use { stream ->
            properties.load(stream)
        }
    }
    return properties
}
