// pr-checks only: the Google Maven Central mirror serves Central's artifacts in
// this run, taking repo.maven.apache.org's place in the settings repositories.
// Several PR runs downloading from Central at once draw 429s from GitHub runners'
// shared egress, and Gradle does not fall through to a later repository on a
// server error — only on a 404 — so the mirror must be the repository that is
// asked first, not a fallback after it. The swap is URL-only: the repository's
// position, and every other repository, stay exactly as settings.gradle.kts
// declares them.
settingsEvaluated {
    val central = "https://repo.maven.apache.org/maven2/"
    val mirror = "https://maven-central.storage-download.googleapis.com/maven2"
    dependencyResolutionManagement {
        repositories {
            repositories
                .filterIsInstance<org.gradle.api.artifacts.repositories.MavenArtifactRepository>()
                .firstOrNull { it.url.toString() == central }
                ?.url = uri(mirror)
        }
    }
    println("pr-checks mirror init: repositories now " +
        dependencyResolutionManagement.repositories.joinToString(", ") {
            (it as? org.gradle.api.artifacts.repositories.MavenArtifactRepository)?.url.toString()
        })
}
