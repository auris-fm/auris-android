plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.compose.compiler)
}

android {
    testOptions {
        unitTests {
            // The spoken-template resources (voice_spoken_templates + the per-locale daily-limit
            // overlay) are read through Robolectric in SpokenTemplateResolverLocaleTest, which
            // requires the merged resources on the unit-test classpath.
            isIncludeAndroidResources = true
        }
    }
    defaultConfig {
        // Robolectric's bundled android-all tops out at API 36 while minSdk here is 35 and compileSdk
        // is 37; the generated manifest's uses-sdk tripped the Robolectric package parser
        // ("Requires newer sdk version"), failing every Robolectric test before it ran. Pin the SDK
        // the unit-test package is built at; class-level @Config(sdk = ...) still picks the runtime.
        minSdk = 35
    }
    namespace = "au.com.shiftyjelly.pocketcasts.voicecontrol"
    testOptions {
        unitTests {
            // Needed ONLY by RealServiceLifecycleControlTest, which builds the production Service and
            // therefore needs the real manifest and resources.
            isIncludeAndroidResources = true
        }
    }
    buildFeatures {
        buildConfig = true
        prefab = true
        compose = true
    }
    ndkVersion = "27.0.12077973"
    defaultConfig {
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_LD_FLAGS=-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384",
                )
                // Pre-populated native dependency trees, when the caller prepared them. Without
                // these, CMake clones llama.cpp and oboe once per ABI at configure time; with them
                // every ABI shares one tree per pin and clones nothing. Set by the release step
                // through .buildkite/scripts/native-deps.sh; absent for a plain local build, which
                // then fetches as before.
                System.getenv("AURIS_NATIVE_CMAKE_ARGS")
                    ?.split(" ")
                    ?.filter { it.isNotBlank() }
                    ?.let { arguments += it }
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    ksp(libs.dagger.hilt.compiler)
    ksp(libs.hilt.compiler)

    api(libs.dagger.hilt.android)

    implementation(libs.androidx.core.ktx)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.rx2)
    // onnxruntime .so provided by sherpa-onnx JNI libs in jniLibs/; headers are bundled in src/main/cpp/
    implementation(libs.timber)
    // Platform deferred-transfer scheduling for the upload drain (spec: reuse existing scheduler).
    implementation(libs.work.runtime)
    implementation(libs.hilt.work)
    implementation(libs.mlkit.translate)
    // Local voice model release archives are tar.bz2 (supertonic upstream).
    implementation(libs.commons.compress)

    implementation(libs.moshi)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.config)
    implementation(projects.modules.services.analytics)
    implementation(projects.modules.services.coroutines)
    implementation(projects.modules.services.localization)
    implementation(projects.modules.services.preferences)
    implementation(projects.modules.services.repositories)
    implementation(projects.modules.services.servers)
    implementation(projects.modules.services.utils)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.activity)

    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.robolectric)
    testImplementation(libs.dagger.hilt.android.testing)
    kspTest(libs.dagger.hilt.compiler)
    testImplementation(libs.work.test)
    // Plain-JVM org.json implementation so unit tests exercise real JSON parsing (the
    // android.jar org.json classes throw 'not mocked' without Robolectric).
    testImplementation("org.json:json:20240303")
    testImplementation(libs.okHttp.mockwebserver)
    testImplementation(libs.turbine)
    testImplementation(projects.modules.services.sharedtest)
}

// Ensure Gradle tracks native source file changes for build-cache invalidation.
// android_gradle_build.json only tracks CMakeLists.txt, so .cpp/.h changes would
// otherwise let the build cache (org.gradle.caching=true) serve stale .so outputs.
tasks.configureEach {
    if (name.matches(Regex("buildCMake(RelWithDebInfo|Release|Debug)\\[.+]"))) {
        inputs.dir(layout.projectDirectory.dir("src/main/cpp"))
            .withPropertyName("nativeSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}
