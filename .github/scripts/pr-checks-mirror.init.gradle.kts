// pr-checks only: a Maven Central mirror appended after the settings repositories.
// With several PR runs downloading at once, GitHub runners' shared egress can draw a
// 429 from repo.maven.apache.org mid-build; Gradle then moves on to this mirror
// instead of failing the run. Appended last, so it only serves what Central refuses.
settingsEvaluated {
    dependencyResolutionManagement {
        repositories {
            maven {
                url = uri("https://maven-central.storage-download.googleapis.com/maven2")
            }
        }
    }
}
