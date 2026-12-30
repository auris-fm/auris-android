import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.sentry)
    alias(libs.plugins.google.services)
    alias(libs.plugins.compose.compiler)
}

sentry {
    // Project slug from secret.properties via the root extras (never hard-coded: the
    // release lane picks the per-flavor project from the same file as the auth token).
    projectName = project.findProperty("sentryAndroidProject")?.toString()
}

android {
    namespace = "au.com.shiftyjelly.pocketcasts"

    defaultConfig {
        applicationId = project.property("applicationId").toString()
        targetSdk = project.property("targetSdkVersion") as Int
        multiDexEnabled = true
    }

    sourceSets {
        getByName("test") {
            kotlin.srcDir("src/sharedTest/kotlin")
        }
        getByName("androidTest") {
            kotlin.srcDir("src/sharedTest/kotlin")
            assets.directories.add("$rootDir/modules/services/model/schemas")
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
        compose = true
    }

    // AGP 9.5 registers the Compose Preview runfiles task (generate*ComposePreviewRunfiles)
    // for every variant and REFUSES task creation unless every variant has unit tests that
    // include Android resources; with the configuration cache on (the default) even a bare
    // `./gradlew :app:tasks` failed. Release unit tests are off by default, so they are
    // enabled here to satisfy the task registration (never run by any lane).
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    androidComponents {
        beforeVariants { variant ->
            (variant as? com.android.build.api.variant.HasUnitTestBuilder)?.enableUnitTest = true
        }
    }

    buildTypes {
        named("debug") {
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
            // Disable JNI check overhead so native inference runs at release speed.
            isJniDebuggable = false

            // The source commit every debug-log batch carries (docs/specs/debug-log-upload.md,
            // Identity). One field, on the ONE module and variant that reads it, so no other
            // module's BuildConfig recompiles per commit. A ValueSource, so a new HEAD invalidates the configuration
            // cache instead of freezing an older SHA. Blank without a git checkout.
            buildConfigField(
                "String",
                "AURIS_COMMIT",
                "\"" + providers.of(HeadCommitValueSource::class) {}.get().trim() + "\"",
            )
        }

        named("debugProd") {
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
        }

        maybeCreate("prototype").apply {
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
        }

        named("release") {
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"

            // ONE decision, made once in root build.gradle.kts: the plugin's credentials come
            // from secret.properties (copied into the root extras by dependencies.gradle.kts),
            // and the upload runs only when CI is set and the skip flag is off. Re-deriving any
            // part of that here is how the warning and the upload drifted apart before; this
            // reads the root's answer, adds this module's own slug, and says exactly which
            // pieces are missing. A DELIBERATE skip (local build outside CI, or the skip
            // flag) is reported as skipped, never as missing configuration.
            val appSlugBlank = project.findProperty("sentryAndroidProject")?.toString().isNullOrBlank()
            @Suppress("UNCHECKED_CAST")
            val missing = (project.extra["aurisSentryMissing"] as? List<String> ?: emptyList()) +
                listOfNotNull(if (appSlugBlank) "sentryAndroidProject" else null)
            val skipReason = project.extra["aurisSentrySkipReason"] as? String
            when {
                missing.isNotEmpty() -> println(
                    "WARNING: Sentry configuration not found (missing: ${missing.joinToString(", ")}). " +
                        "The ProGuard mapping files won't be uploaded.",
                )
                skipReason != null -> println(
                    "NOTE: Sentry mapping upload skipped ($skipReason); this is the intended behavior here.",
                )
            }
        }
    }

    lint {
        checkDependencies = true
    }
}

dependencies {
    ksp(libs.dagger.hilt.compiler)
    ksp(libs.hilt.compiler)

    implementation(platform(libs.compose.bom))
    implementation(platform(libs.firebase.bom))

    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.mediarouter)
    implementation(libs.automattic.crashlogging)
    implementation(libs.coil)
    implementation(libs.coil.network.okhttp)
    implementation(libs.compose.ui)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.rx2)
    implementation(libs.dagger.hilt.android)
    implementation(libs.dagger.hilt.core)
    constraints {
        implementation(libs.datastore) {
            because("Force using the latest datastore version to stop the app crashing with Glance widgets. Glance and Horologist libraries both include this library. Pull request https://github.com/Automattic/pocket-casts-android/pull/4031.")
        }
    }
    implementation(libs.encryptedlogging)
    implementation(libs.firebase.config)
    implementation(libs.fragment.ktx)
    implementation(libs.guava)
    implementation(libs.hilt.work)
    implementation(libs.horologist.auth.data.phone)
    implementation(libs.horologist.datalayer)
    implementation(libs.lifecycle.reactivestreams.ktx)
    implementation(libs.material)
    implementation(libs.moshi)
    implementation(libs.okhttp)
    implementation(libs.play.cast)
    implementation(libs.play.wearable)
    implementation(libs.retrofit)
    implementation(libs.rx2.java)
    implementation(libs.rx2.kotlin)
    implementation(libs.rx2.relay)
    implementation(libs.timber)
    implementation(libs.work.runtime)

    implementation(projects.modules.features.account)
    implementation(projects.modules.features.appreview)
    implementation(projects.modules.features.discover)
    implementation(projects.modules.features.engage)
    implementation(projects.modules.features.endofyear)
    implementation(projects.modules.features.filters)
    implementation(projects.modules.features.navigation)
    implementation(projects.modules.features.player)
    implementation(projects.modules.features.podcasts)
    implementation(projects.modules.features.profile)
    implementation(projects.modules.features.referrals)
    implementation(projects.modules.features.reimagine)
    implementation(projects.modules.features.search)
    implementation(projects.modules.features.settings)
    implementation(projects.modules.features.shared)
    implementation(projects.modules.features.taskerplugin)
    implementation(projects.modules.features.widgets)
    implementation(projects.modules.services.analytics)
    implementation(projects.modules.services.compose)
    implementation(projects.modules.services.coroutines)
    implementation(projects.modules.services.crashlogging)
    implementation(projects.modules.services.deeplink)
    implementation(projects.modules.services.localization)
    implementation(projects.modules.services.mediaNoop)
    implementation(projects.modules.services.model)
    implementation(projects.modules.services.preferences)
    implementation(projects.modules.services.repositories)
    implementation(projects.modules.services.servers)
    implementation(projects.modules.services.sharing)
    implementation(projects.modules.services.ui)
    implementation(projects.modules.services.utils)
    implementation(projects.modules.services.views)
    implementation(projects.modules.services.voice)

    debugImplementation(libs.compose.ui.tooling)

    debugProdImplementation(libs.compose.ui.tooling)

    testImplementation(libs.androidx.test.core)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.turbine)
    // The staging-variant artifact check reads the merged resources and BuildConfig of the
    // variant under test (docs/specs/build-variants.md, Tests).
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.compose.ui.test.junit)
    // The staging debug-log transport test asserts the real request carries no
    // Authorization header (docs/specs/debug-log-upload.md).
    testImplementation(libs.okHttp.mockwebserver)
    // MainActivity is an @AndroidEntryPoint: the foreground terms notice wiring is
    // exercised against the real activity under Robolectric with Hilt's test application.
    testImplementation(libs.dagger.hilt.android.testing)
    kspTest(libs.dagger.hilt.compiler)
    testImplementation(libs.work.test)

    testImplementation(projects.modules.services.sharedtest)
    testImplementation(projects.modules.services.analytics.testing)

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.test.junit.ext)
    // Auris device tests use GrantPermissionRule (mic permission gates).
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.lifecycle.process)
    androidTestImplementation(libs.androidx.uiautomator)
    androidTestImplementation(libs.compose.activity)
    androidTestImplementation(libs.compose.ui.test.junit)
    androidTestImplementation(libs.coroutines.test)
    androidTestImplementation(libs.jsonassert)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.hilt.lifecycle.viewmodel.compose)
    androidTestImplementation(libs.mockito.android)
    androidTestImplementation(libs.mockito.core)
    androidTestImplementation(libs.mockito.kotlin)
    androidTestImplementation(libs.navigation.compose)
    androidTestImplementation(libs.navigation.runtime)
    androidTestImplementation(libs.navigation.testing)
    androidTestImplementation(libs.okHttp.mockwebserver)
    androidTestImplementation(libs.retrofit.moshi)
    androidTestImplementation(libs.room)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.turbine)
    androidTestImplementation(libs.work.test)

    androidTestImplementation(projects.modules.services.sharedtest)
    androidTestImplementation(projects.modules.services.analytics.testing)
}

/** The source commit, computed at execution time so the configuration cache stays honest. */
abstract class HeadCommitValueSource : ValueSource<String, ValueSourceParameters.None> {
    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String {
        val output = ByteArrayOutputStream()
        try {
            execOperations.exec {
                commandLine("git", "rev-parse", "--short", "HEAD")
                standardOutput = output
                isIgnoreExitValue = true
            }
        } catch (t: Exception) {
            return ""
        }
        return output.toString().trim()
    }
}
