import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.dsl.Lint
import com.android.build.gradle.AppPlugin
import com.android.build.gradle.BasePlugin
import com.android.build.gradle.LibraryPlugin
import com.automattic.android.measure.reporters.InternalA8cCiReporter
import com.automattic.android.measure.reporters.RemoteBuildCacheMetricsReporter
import com.automattic.android.measure.reporters.SlowSlowTasksMetricsReporter
import com.diffplug.gradle.spotless.SpotlessTask
import com.google.devtools.ksp.gradle.KspExtension
import com.google.devtools.ksp.gradle.KspGradleSubplugin
import io.sentry.android.gradle.extensions.InstrumentationFeature
import io.sentry.android.gradle.extensions.SentryPluginExtension
import java.util.EnumSet
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.aboutlibraries) apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.sentry) apply false
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.measure.builds)
    alias(libs.plugins.protobuf) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.dependency.analysis)
    alias(libs.plugins.room) apply false
}

apply(from = rootProject.file("dependencies.gradle.kts"))
apply(from = "scripts/git-hooks/install.gradle")

measureBuilds {
    enable = project.extra.properties["measureBuildsEnabled"]?.toString().toBoolean()
    onBuildMetricsReadyListener {
        val report = this@onBuildMetricsReadyListener
        SlowSlowTasksMetricsReporter.report(report)
        RemoteBuildCacheMetricsReporter.report(report)
        InternalA8cCiReporter.reportBlocking(
            metricsReport = report,
            projectName = "pocketcasts",
            authToken = project.extra.get("appsMetricsToken").toString(),
        )
    }
    attachGradleScanId = false
}

dependencyAnalysis {
    structure {
        ignoreKtx(true)
    }

    issues {
        all {
            onUsedTransitiveDependencies {
                severity("warn")
            }

            onRuntimeOnly {
                severity("warn")
                exclude("org.jetbrains.kotlinx:kotlinx-coroutines-android")
            }

            onUnusedDependencies {
                // Mockito Android is incorrectly reported
                // We need it to run instrumentation tests that mock Android classes
                exclude("org.mockito:mockito-android")
                // Multiplatform artifact that the plugin only sees as its Android variant
                exclude("sh.calvin.reorderable:reorderable")
            }
        }

        // The Hilt Gradle plugin fails the build without hilt-android, even when no code uses it directly
        listOf(
            ":modules:services:coroutines",
            ":modules:services:media-noop",
            ":modules:services:payment",
        ).forEach { path ->
            project(path) {
                onUnusedDependencies {
                    exclude("com.google.dagger:hilt-android")
                }
            }
        }

        project(":app") {
            onIncorrectConfiguration {
                severity("warn")
                exclude("org.jetbrains.kotlin:kotlin-stdlib")
            }
        }

    }
}

val ktlintVersion = libs.versions.ktlint.asProvider().get()
val ktlintComposeRules = libs.ktlint.compose.rules.get().toString()
val spotlessPreCommitFiles = providers.gradleProperty("spotlessPreCommitFiles").orNull
    ?.let { fileList ->
        file(fileList)
            .readLines()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { rootProject.file(it) }
            .filter { it.isFile }
    }
val spotlessPreCommitKotlinFiles = spotlessPreCommitFiles?.filter { file ->
    val path = file.relativeTo(rootDir).invariantSeparatorsPath
    path.endsWith(".kt") &&
        "/uniffi/" !in path &&
        "/.cxx/" !in path &&
        (
            path.startsWith("app/src/") ||
                path.startsWith("automotive/src/") ||
                path.startsWith("tv/src/") ||
                path.startsWith("wear/src/") ||
                (path.startsWith("modules/") && "/src/" in path)
            )
}
val spotlessPreCommitKotlinGradleFiles = spotlessPreCommitFiles?.filter { file ->
    val path = file.relativeTo(rootDir).invariantSeparatorsPath
    path.endsWith(".kts") && "/" !in path
}

spotless {
    val ktLintConfigOverride = mapOf(
        "ktlint_standard_function-expression-body" to "disabled",
        "ktlint_standard_multiline-expression-wrapping" to "disabled",
        "ktlint_standard_backing-property-naming" to "disabled",
        "ktlint_function_naming_ignore_when_annotated_with" to "Composable",
    )
    val ktLintConfigComposeOverride = mapOf(
        "ktlint_compose_compositionlocal-allowlist" to "disabled",
    )

    kotlin {
        if (spotlessPreCommitKotlinFiles != null) {
            target(spotlessPreCommitKotlinFiles)
        } else {
            target(
                fileTree(rootDir) {
                    include(
                        "app/src/**/*.kt",
                        "automotive/src/**/*.kt",
                        "modules/**/src/**/*.kt",
                        "tv/src/**/*.kt",
                        "wear/src/**/*.kt",
                    )
                    exclude(
                        "**/build/**",
                        "**/.cxx/**",
                        "**/uniffi/**",
                        "vendor/**",
                        ".git/**",
                        ".gradle/**",
                        ".idea/**",
                    )
                },
            )
        }

        ktlint(ktlintVersion)
            .editorConfigOverride(ktLintConfigOverride + ktLintConfigComposeOverride)
            .customRuleSets(listOf(ktlintComposeRules))
    }

    kotlinGradle {
        if (spotlessPreCommitKotlinGradleFiles != null) {
            target(spotlessPreCommitKotlinGradleFiles)
        } else {
            target("*.kts")
        }
        ktlint(ktlintVersion).editorConfigOverride(ktLintConfigOverride)
    }
}

tasks.withType(SpotlessTask::class.java).configureEach {
    notCompatibleWithConfigurationCache("https://github.com/diffplug/spotless/issues/987")
}

val javaTarget = JvmTarget.fromTarget(libs.versions.java.get())

subprojects {
    apply(plugin = rootProject.libs.plugins.dependency.analysis.get().pluginId)

    plugins.withType<KotlinBasePlugin>().configureEach {
        tasks.withType<KotlinCompilationTask<KotlinJvmCompilerOptions>>().configureEach {
            compilerOptions {
                jvmTarget.set(javaTarget)
                allWarningsAsErrors.set(true)
                optIn.addAll("kotlin.RequiresOptIn")
            }
        }
    }

    plugins.withType<KspGradleSubplugin>().configureEach {
        configure<KspExtension> {
            arg("skipPrivatePreviews", "true")
        }
    }

    plugins.withId(rootProject.libs.plugins.sentry.get().pluginId) {
        applyCommonSentryConfiguration()
    }

    configurations.configureEach {
        // Exclude the NDK from the Sentry Android SDK as we don't use it.
        exclude("io.sentry", "sentry-android-ndk")

        // https://github.com/android/android-test/issues/999
        if (name == "androidTestImplementation") {
            exclude("com.google.protobuf", "protobuf-lite")
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        sourceCompatibility = javaTarget.target
        targetCompatibility = javaTarget.target
    }

    val configureLint: Lint.() -> Unit = {
        baseline = project.file("lint-baseline.xml")
        lintConfig = rootProject.file("lint.xml")
        xmlReport = true
        sarifReport = System.getenv()["CI"].toBoolean()
        abortOnError = true

        checkAllWarnings = false
        warningsAsErrors = false

        checkTestSources = false
        checkGeneratedSources = false

        // Uncomment this when regenerating baseline files
        // ignoreWarnings = true

        // There's no point in slowing down assembling of release builds
        // since we execute lint explicitly on CI in a separate action
        checkReleaseBuilds = false
    }

    val canSignRelease = project.property("canSignRelease") == true

    // The staging app is signed with the real staging key, so a build can install over an
    // existing `fm.auris.debug` and keep its data. The key is never in the repo: the properties
    // file path comes from `stagingSigningProperties`, set in `~/.gradle/gradle.properties` for a
    // developer machine. Packaging the debug APK without it fails (see the guard) instead of
    // producing a debug-key APK that Android refuses to install over the staging one.
    //
    // Only `:app` is the phone app that becomes the staging install. The other app modules keep
    // the plain debug key, so they build on a machine without the staging key.
    //
    // Resolved once here: the configuration cache forbids reaching for `project` while a task
    // runs, so the guard captures this value rather than looking it up again.
    val stagingSigning = if (path == ":app") resolveStagingSigning(rootProject, project) else null

    plugins.withType<BasePlugin>().configureEach {
        configure<CommonExtension> {
            compileSdk = project.property("compileSdkVersion") as Int

            with(compileOptions) {
                isCoreLibraryDesugaringEnabled = true
                sourceCompatibility = JavaVersion.toVersion(javaTarget.target)
                targetCompatibility = JavaVersion.toVersion(javaTarget.target)
            }

            with(defaultConfig) {
                minSdk = project.property("minSdkVersion") as Int

                buildConfigField("boolean", "IS_PROTOTYPE", "false")

                buildConfigField("int", "VERSION_CODE", "${project.property("versionCode")}")
                buildConfigField("String", "VERSION_NAME", "\"${project.property("versionName")}\"")
                buildConfigField("String", "SETTINGS_ENCRYPT_SECRET", "\"${project.property("settingsEncryptSecret")}\"")
                buildConfigField("String", "SHARING_SERVER_SECRET", "\"${project.property("sharingServerSecret")}\"")
                buildConfigField("String", "GOOGLE_SIGN_IN_SERVER_CLIENT_ID", "\"${project.property("googleSignInServerClientId")}\"")
                buildConfigField("String", "SENTRY_DSN", "\"${project.property("pocketcastsSentryDsn")}\"")
                buildConfigField("String", "BUILD_PLATFORM", "\"${project.property("buildPlatform")}\"")
                buildConfigField("String", "ENCRYPTION_KEY", "\"${project.property("encryptionKey")}\"")
                buildConfigField("String", "APP_SECRET", "\"${project.property("appSecret")}\"")
                buildConfigField("String", "META_APP_ID", "\"${project.property("metaAppId")}\"")

                buildConfigField("String", "SERVER_MAIN_URL", "\"https://refresh.pocketcasts.com\"")
                buildConfigField("String", "SERVER_API_URL", "\"https://api.pocketcasts.com\"")
                buildConfigField("String", "SERVER_CACHE_URL", "\"https://cache.pocketcasts.com\"")
                buildConfigField("String", "SEARCH_API_URL", "\"https://search.pocketcasts.com\"")
                buildConfigField("String", "SERVER_CACHE_HOST", "\"cache.pocketcasts.com\"")
                buildConfigField("String", "SERVER_STATIC_URL", "\"https://static.pocketcasts.com\"")
                buildConfigField("String", "SERVER_SHARING_URL", "\"https://sharing.pocketcasts.com\"")
                buildConfigField("String", "SERVER_SHORT_URL", "\"https://pca.st\"")
                buildConfigField("String", "SERVER_SHORT_HOST", "\"pca.st\"")
                buildConfigField("String", "SERVER_WEB_PLAYER_HOST", "\"play.pocketcasts.com\"")
                buildConfigField("String", "WEB_BASE_HOST", "\"pocketcasts.com\"")
                buildConfigField("String", "SERVER_LIST_URL", "\"https://lists.pocketcasts.com\"")
                buildConfigField("String", "SERVER_LIST_HOST", "\"lists.pocketcasts.com\"")
                buildConfigField("String", "SERVER_SHOW_NOTES_URLS", "\"https://shownotes.pocketcasts.com\"")
                buildConfigField("String", "WEB_FEEDS_API_URL", "\"https://web-feeds-api.pocketcasts.com\"")
                buildConfigField("String", "AURIS_GATEWAY_URL", "\"\"")

                testInstrumentationRunner = project.property("testInstrumentationRunner") as String
                testApplicationId = "au.com.shiftyjelly.pocketcasts.test${project.name.replace("-", "_")}"
                vectorDrawables.useSupportLibrary = true
            }

            testOptions.animationsDisabled = true

            packaging.resources.excludes += listOf(
                "META-INF/rxjava.properties",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/licenses/ASM",
                // Fixes issue running './gradlew connectedDebugAndroidTest' with clashing testing libraries.
                "**/attach_hotspot_windows.dll",
            )

            signingConfigs {
                // The plain debug key, kept under its own name so a build type that must NOT
                // carry the staging signature can ask for it explicitly. `debugProd` shares
                // `fm.auris.debug` with the staging app, so signing it with the staging key
                // would let a production-API build install over the staging app unrefused.
                maybeCreate("debugKey").apply {
                    storeFile = rootProject.file("debug.keystore")
                    storePassword = "debugkey"
                    keyAlias = "debugkey"
                    keyPassword = "debugkey"
                }

                maybeCreate("debug").apply {
                    if (stagingSigning != null) {
                        storeFile = stagingSigning.storeFile
                        storePassword = stagingSigning.storePassword
                        keyAlias = stagingSigning.keyAlias
                        keyPassword = stagingSigning.keyPassword
                    } else {
                        storeFile = rootProject.file("debug.keystore")
                        storePassword = "debugkey"
                        keyAlias = "debugkey"
                        keyPassword = "debugkey"
                    }
                }

                if (canSignRelease) {
                    maybeCreate("release").apply {
                        storeFile = project.property("storeFile") as File
                        storePassword = project.property("storePassword") as String
                        keyAlias = project.property("keyAlias") as String
                        keyPassword = project.property("keyPassword") as String
                    }
                }
            }

            buildTypes {
                named("debug") {
                    isPseudoLocalesEnabled = true
                    enableUnitTestCoverage = false
                    enableAndroidTestCoverage = false
                    ext.set("alwaysUpdateBuildId", false)

                    buildConfigField("String", "SERVER_MAIN_URL", "\"https://refresh.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_API_URL", "\"https://api.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_CACHE_URL", "\"https://podcast-api.pocketcasts.net\"")
                    buildConfigField("String", "SEARCH_API_URL", "\"https://search.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_CACHE_HOST", "\"podcast-api.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_STATIC_URL", "\"https://static.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_SHARING_URL", "\"https://sharing.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_SHORT_URL", "\"https://pcast.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_SHORT_HOST", "\"pcast.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_WEB_PLAYER_HOST", "\"play.pocketcasts.net\"")
                    buildConfigField("String", "WEB_BASE_HOST", "\"pocketcasts.net\"")
                    buildConfigField("String", "SERVER_LIST_URL", "\"https://lists.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_LIST_HOST", "\"lists.pocketcasts.net\"")
                    buildConfigField("String", "SERVER_SHOW_NOTES_URLS", "\"https://shownotes.pocketcasts.net\"")
                    buildConfigField("String", "WEB_FEEDS_API_URL", "\"https://web-feeds-api.pocketcasts.net\"")
                    // DEBUG-ONLY staging gateway for the authorized multi-turn test: points the debug
                    // build's cloud-route default at api-staging.auris.fm so the installed build is
                    // pre-pointed and the owner only needs to log in. Production configuration is
                    // unchanged — release builds carry no AURIS_GATEWAY_URL default.
                    buildConfigField("String", "AURIS_GATEWAY_URL", "\"https://api-staging.auris.fm\"")
                }

                maybeCreate("debugProd").apply {
                    isPseudoLocalesEnabled = true
                    enableUnitTestCoverage = false
                    enableAndroidTestCoverage = false
                    ext.set("alwaysUpdateBuildId", false)

                    buildConfigField("boolean", "DEBUG", "true")
                }

                maybeCreate("prototype").apply {
                    buildConfigField("boolean", "IS_PROTOTYPE", "true")
                }
            }
        }

        dependencies {
            val coreLibraryDesugaring by configurations
            coreLibraryDesugaring(libs.desugar.jdk)
        }
    }

    // The account session token only ever goes to a fixed Auris origin. A build type can add its
    // own (a local gateway for a debug run); the type it is derived from still decides whether the
    // shipping origin is on the list, so a debug override can widen it without ever narrowing it.
    val aurisTokenOrigins = listOf("https://api.auris.fm")
    val debugAurisTokenOrigins = aurisTokenOrigins + "https://api-staging.auris.fm"

    // The Auris account API base, per build type (docs/specs/accounts.md#routes): staging for
    // debug-family builds, production for anything that ships or talks to production.
    val debugAurisAccountBase = "https://api-staging.auris.fm"
    val prodAurisAccountBase = "https://api.auris.fm"

    plugins.withType<LibraryPlugin>().configureEach {
        configure<LibraryExtension> {
            defaultConfig {
                // Every build type must define both fields: the token interceptor and the account
                // routes read them, so a missing type is a compile failure, not a silent host.
                buildConfigField("String", "AURIS_ACCOUNT_BASE_URL", "\"$debugAurisAccountBase\"")
                buildConfigField("String", "AURIS_TOKEN_ORIGINS", "\"${debugAurisTokenOrigins.joinToString(",")}\"")
            }
            buildTypes {
                debug {
                    buildConfigField("String", "AURIS_TOKEN_ORIGINS", "\"${debugAurisTokenOrigins.joinToString(",")}\"")
                }
                named("release") {
                    isMinifyEnabled = false
                    buildConfigField("String", "AURIS_ACCOUNT_BASE_URL", "\"$prodAurisAccountBase\"")
                    buildConfigField("String", "AURIS_TOKEN_ORIGINS", "\"${aurisTokenOrigins.joinToString(",")}\"")
                }
                maybeCreate("debugProd").apply {
                    buildConfigField("String", "AURIS_ACCOUNT_BASE_URL", "\"$prodAurisAccountBase\"")
                    buildConfigField("String", "AURIS_TOKEN_ORIGINS", "\"${aurisTokenOrigins.joinToString(",")}\"")
                }
                maybeCreate("prototype").apply {
                    buildConfigField("String", "AURIS_ACCOUNT_BASE_URL", "\"$prodAurisAccountBase\"")
                    buildConfigField("String", "AURIS_TOKEN_ORIGINS", "\"${aurisTokenOrigins.joinToString(",")}\"")
                }
            }
        }
        dependencies {
            val lintChecks by configurations
            lintChecks(libs.security.lint)
            lintChecks(libs.wordpress.lint)
        }
    }

    plugins.withType<AppPlugin>().configureEach {
        // Packaging the staging debug APK without the staging key would produce an APK that
        // Android refuses to install over an existing staging app -- and getting past that
        // means an uninstall, which wipes the user's data. So the debug APK is not packaged at
        // all without the key.
        //
        // The check runs when the task EXECUTES, not while the project configures: CI runs
        // `testDebugUnitTest` with no key, and failing at configuration would break every build
        // there. CI never packages a debug APK, so it never reaches this.
        if (path == ":app") {
            val stagingKeySupplied = stagingSigning != null
            // packageDebug writes the APK and bundleDebug the AAB, and each signs with the same
            // `debug` config, so both need the guard: guarding only the APK would leave a bundle
            // silently signed with the debug key. There is no separate sign task for an AAB in
            // this AGP version -- bundleDebug does the signing itself.
            tasks.matching { it.name == "packageDebug" || it.name == "bundleDebug" }.configureEach {
                doFirst {
                    check(stagingKeySupplied) {
                        "the staging debug build needs the staging signing key: set " +
                            "stagingSigningProperties in ~/.gradle/gradle.properties to the staging " +
                            "properties file (or pass -PstagingSigningProperties=<path>)"
                    }
                }
            }
        }

        configure<ApplicationExtension> {
            defaultConfig.versionCode = project.property("versionCode") as Int
            defaultConfig.versionName = project.property("versionName") as String

            lint(configureLint)

            buildTypes {
                named("debug") {
                    applicationIdSuffix = ".debug"

                    signingConfig = signingConfigs.getByName("debug")
                }

                // debugProd talks to the production API while sharing `fm.auris.debug` with the
                // staging app. Signed with the staging key it would install over that app without
                // Android objecting, putting a production build where the staging one belongs.
                // The plain debug key keeps them apart: Android refuses the install instead.
                maybeCreate("debugProd").apply {
                    isDebuggable = true
                    applicationIdSuffix = ".debug"

                    signingConfig = signingConfigs.getByName("debugKey")
                }

                maybeCreate("prototype").apply {
                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles.addAll(
                        listOf(
                            getDefaultProguardFile("proguard-android-optimize.txt"),
                            rootProject.file("proguard-rules.pro"),
                            rootProject.file("proguard-rules-no-obfuscate.pro"),
                        ),
                    )

                    if (canSignRelease) {
                        signingConfig = signingConfigs.getByName("release")
                    }
                }

                named("release") {
                    if (canSignRelease) {
                        signingConfig = signingConfigs.getByName("release")
                    }

                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles.addAll(
                        listOf(
                            getDefaultProguardFile("proguard-android-optimize.txt"),
                            rootProject.file("proguard-rules.pro"),
                        ),
                    )
                }
            }
        }

        // Without the upload key a release build still succeeds, unsigned, and only fails once something uploads it.
        // Prototype is deliberately unsigned (AGENTS.md): only the release packages are guarded.
        tasks.matching { it.name.matches(Regex("packageRelease(Bundle)?")) }.configureEach {
            doFirst {
                if (!canSignRelease) {
                    throw GradleException(
                        "The upload keystore or its credentials are missing, so this release build would not be signed. " +
                            "Please run `bundle exec fastlane run configure_apply` to apply secrets.",
                    )
                }
            }
        }

        // Set Gradle property 'au.com.shiftyjelly.pocketcasts.leakcanary=true' to enable Leak Canary.
        // You can do this using the gradle.properties file or any other available Gradle mechanism.
        // See: https://docs.gradle.org/current/userguide/build_environment.html#sec:project_properties
        if (properties["au.com.shiftyjelly.pocketcasts.leakcanary"]?.toString().toBoolean()) {
            dependencies {
                val implementation by configurations
                implementation(libs.leakcanary)
            }
        }
        dependencies {
            val lintChecks by configurations
            lintChecks(libs.security.lint)
            lintChecks(libs.wordpress.lint)
        }
    }
}

/**
 * TRUE when this build carries what the Sentry mapping upload needs.
 *
 * How the values reach the plugin (io.sentry.android.gradle 6.19.0), cited from its source:
 * the extension's `authToken` is handed ONLY to the sentry-cli child process
 * (SentryCliExecTask.setSentryAuthTokenEnv, SentryCliProvider.kt:257) — the Gradle JVM's
 * SENTRY_AUTH_TOKEN is never read, and a blank extension field becomes `SENTRY_AUTH_TOKEN=""`.
 * `org`/`project` come from the root extra properties `sentryOrg`/`sentryProject`
 * (SentryPlugin.kt:53-55, 72-73) when the extension does not set them; in THIS build each
 * module sets the extension's `projectName` from its own property (app:
 * `sentryAndroidProject`, automotive: `sentryAutomotiveProject`, wear: `sentryWearProject`),
 * so the root extra is unused. `sentry.properties` is only consulted for the CLI executable
 * path.
 *
 * The credentials themselves come from ONE place: `secret.properties`, which
 * dependencies.gradle.kts copies into the root project's extra properties (subproject
 * findProperty sees those; probed empirically). The warning in each module and the upload
 * itself must read THIS function, never re-derive it, or a skipped upload can go un-warned.
 */
fun sentryConfigurationState(project: Project): SentryConfigState {
    val authToken = project.findProperty("sentryAuthToken")?.toString()
    val org = project.findProperty("sentryOrg")?.toString()
    val ci = System.getenv()["CI"].toBoolean()
    val skip = project.properties["skipSentryProguardMappingUpload"]?.toString().toBoolean()
    val uploadEnabled = ci && !skip
    val missing = buildList {
        if (authToken.isNullOrBlank()) add("sentryAuthToken")
        if (org.isNullOrBlank()) add("sentryOrg")
    }
    // A DELIBERATE skip is not a missing configuration: a local release build
    // outside CI, or -PskipSentryProguardMappingUpload=true, means the upload is
    // intended to be off. Reporting that as "configuration not found" is a
    // false alarm; the reason is carried separately so the modules can say so.
    val skipReason = when {
        skip -> "skipSentryProguardMappingUpload"
        !ci -> "CI"
        else -> null
    }
    return SentryConfigState(uploadEnabled = uploadEnabled, missing = missing, skipReason = skipReason)
}

data class SentryConfigState(
    val uploadEnabled: Boolean,
    val missing: List<String>,
    val skipReason: String? = null,
) {
    val wired: Boolean get() = uploadEnabled && missing.isEmpty()
}

fun Project.applyCommonSentryConfiguration() {
    val state = sentryConfigurationState(this)
    extensions.getByType(SentryPluginExtension::class.java).apply {
        authToken = project.findProperty("sentryAuthToken")?.toString()
        org = project.findProperty("sentryOrg")?.toString()

        val shouldUploadDebugFiles = state.uploadEnabled
        // The module warning guards must read THIS decision, not re-derive it
        // (root's subprojects{} applies the plugin config before module scripts
        // run, so the extra property is set by then). If the two drift, a
        // skipped upload can go un-warned.
        project.extra["aurisSentryUpload"] = shouldUploadDebugFiles
        project.extra["aurisSentryWired"] = state.wired
        project.extra["aurisSentryMissing"] = state.missing
        project.extra["aurisSentrySkipReason"] = state.skipReason
        includeProguardMapping = shouldUploadDebugFiles
        includeSourceContext = shouldUploadDebugFiles

        tracingInstrumentation {
            features.set(EnumSet.allOf(InstrumentationFeature::class.java) - InstrumentationFeature.OKHTTP)
        }
        autoInstallation.enabled = false
        includeDependenciesReport = false
        ignoredBuildTypes = setOf("debug", "debugProd", "prototype")
    }

}

tasks.register("aggregatedLintRelease") {
    group = "verification"
    description = "Run Lint tasks for application modules"

    dependsOn(":app:lintRelease")
}

/**
 * The staging signing key, when the local properties file is supplied.
 *
 * Staging builds share the `debug` signing config, so a build signed with the repo's debug key
 * cannot be installed over an existing staging app: Android rejects it with
 * INSTALL_FAILED_UPDATE_INCOMPATIBLE and the only way in is an uninstall, which wipes the
 * user's data. The staging key lives outside the repo; pass it for a local staging build with
 * `-PstagingSigningProperties=<path>`. Nothing about the key is ever committed.
 */
data class StagingSigning(
    val storeFile: java.io.File,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
)

/** Reads the staging properties file when its path is a Gradle property; otherwise null. */
fun resolveStagingSigning(rootProject: Project, project: Project): StagingSigning? {
    val path = project.findProperty("stagingSigningProperties") as String? ?: return null
    val file = rootProject.file(path)
    check(file.isFile) {
        "stagingSigningProperties points at $path, which does not exist"
    }
    val properties = java.util.Properties().apply { file.inputStream().use { load(it) } }
    fun required(name: String): String = requireNotNull(properties.getProperty(name)) {
        "$path is missing $name"
    }
    return StagingSigning(
        storeFile = rootProject.file(required("signingStagingKeyStoreFile")),
        storePassword = required("signingStagingKeyStorePassword"),
        keyAlias = required("signingStagingKeyAlias"),
        keyPassword = required("signingStagingKeyPassword"),
    )
}
