import java.util.Properties

val versionCodeDifferenceBetweenAppAndAutomotive = 50000
val versionCodeDifferenceBetweenAppAndWear = 50000 + versionCodeDifferenceBetweenAppAndAutomotive
val versionCodeDifferenceBetweenAppAndTv = 50000 + versionCodeDifferenceBetweenAppAndWear

<<<<<<< HEAD
// Upstream 8.26 reads secrets from the CI-decrypted directory; the auris lanes keep the
// repo-root secret.properties convention (PR 173 release lane and the release-script
// controls write there). NON-SIGNING keys come from the repo-root file ONLY: if the
// whole decrypted file were a fallback, a build without the lane's file would
// silently pick up upstream's Sentry DSNs and app keys. Only the signing keys
// (signingKeyStoreFile/...) may fall back to the decrypted dir (its upload.jks).
val rootSecretProperties = loadPropertiesFromFile(file("secret.properties"))
val decryptedSecretProperties = loadPropertiesFromFile(
    File(gradle.extra["decryptedSecretsDir"] as File, "secret.properties"),
)
val secretProperties = Properties().apply {
    putAll(decryptedSecretProperties.filterKeys { it.toString().startsWith("signingKey") })
    putAll(rootSecretProperties)
}
=======
val secretProperties = loadPropertiesFromFile(File(gradle.extra["decryptedSecretsDir"] as File, "secret.properties"))
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
val versionProperties = loadPropertiesFromFile(file("version.properties"))

fun loadPropertiesFromFile(file: File): Properties {
    val properties = Properties()
    if (file.exists()) {
        file.inputStream().use { stream ->
            properties.load(stream)
        }
    }
    return properties
}

// Unfortunately we currently need to rely on a property to separate the version code between app & automotive builds.
// This is mainly because the library modules use the version code information from BuildConfig directly instead
// of receiving from the clients.
//
// On the bright side, the difference between the app & automotive modules is a static number, so even if there is
// an issue and the wrong version code information is used, it'd be easy to identify it.
//
// The long term solution is to move the version information out of the `base.gradle` and into the specific
// app & automotive modules and pass this information to the modules that require it.
val isAutomotiveBuild = (project.findProperty("IS_AUTOMOTIVE_BUILD") as? String)?.toBoolean() ?: false
val isWearBuild = (project.findProperty("IS_WEAR_BUILD") as? String)?.toBoolean() ?: false
val isTvBuild = (project.findProperty("IS_TV_BUILD") as? String)?.toBoolean() ?: false
val getVersionCode = {
    val appVersionCode = versionProperties.getProperty("versionCode", null).toInt()
    when {
        isAutomotiveBuild -> appVersionCode + versionCodeDifferenceBetweenAppAndAutomotive
        isWearBuild -> appVersionCode + versionCodeDifferenceBetweenAppAndWear
        isTvBuild -> appVersionCode + versionCodeDifferenceBetweenAppAndTv
        else -> appVersionCode
    }
}
val getVersionName = {
    val versionName = versionProperties.getProperty("versionName", null)
    when {
        isAutomotiveBuild -> "${versionName}a"
        isWearBuild -> "${versionName}w"
        isTvBuild -> "${versionName}t"
        else -> versionName
    }
}
val getBuildPlatform = {
    when {
        isAutomotiveBuild -> "automotive"
        isWearBuild -> "wear"
        isTvBuild -> "tv"
        else -> "mobile"
    }
}

project.apply {
    extra.apply {
        // Application
        set("applicationId", "fm.auris")

        set("versionName", getVersionName())
        set("versionCode", getVersionCode())
        set("buildPlatform", getBuildPlatform())

        // Android
        set("minSdkVersion", 35)
        set("minSdkVersionWear", 26)
        set("minSdkVersionAutomotive", 28)
        set("minSdkVersionTv", 28)
        set("targetSdkVersion", 36)
        set("targetSdkVersionWear", 36)
        set("targetSdkVersionAutomotive", 35)
        set("targetSdkVersionTv", 36)
        set("compileSdkVersion", 37)
        set("testInstrumentationRunner", "androidx.test.runner.AndroidJUnitRunner")

<<<<<<< HEAD
        // App Signing. The lane (auris-release-aab.sh) writes signingKeyStoreFile +
        // passwords into secret.properties and Gradle must read exactly that path;
        // upstream 8.26's upload.jks in the decrypted dir stays as a fallback.
        val storeFilePath = secretProperties.getProperty("signingKeyStoreFile", null)
=======
        // App Signing
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
        val uploadKeystore = File(gradle.extra["decryptedSecretsDir"] as File, "upload.jks")
        val uploadStorePassword = secretProperties.getProperty("signingKeyStorePassword")
        val uploadKeyAlias = secretProperties.getProperty("signingKeyAlias")
        val uploadKeyPassword = secretProperties.getProperty("signingKeyPassword")
<<<<<<< HEAD
        val storeFile = storeFilePath?.takeIf { it.isNotBlank() }?.let { file(it) }?.takeIf { it.exists() } ?: uploadKeystore
        val canSignRelease = storeFile.exists() &&
            listOf(uploadStorePassword, uploadKeyAlias, uploadKeyPassword).none { it.isNullOrBlank() }
        set("canSignRelease", canSignRelease)
        if (canSignRelease) {
            set("storeFile", storeFile)
=======
        val canSignRelease = uploadKeystore.exists() &&
            listOf(uploadStorePassword, uploadKeyAlias, uploadKeyPassword).none { it.isNullOrBlank() }
        set("canSignRelease", canSignRelease)
        if (canSignRelease) {
            set("storeFile", uploadKeystore)
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
            set("storePassword", uploadStorePassword)
            set("keyAlias", uploadKeyAlias)
            set("keyPassword", uploadKeyPassword)
        }

        // Secrets
        set("settingsEncryptSecret", secretProperties.getProperty("pocketcastsSettingsEncryptSecret", ""))
        set("sharingServerSecret", secretProperties.getProperty("pocketcastsSharingServerSecret", ""))
        val sentryAndroidDsn = secretProperties.getProperty("sentryAndroidDsn", "")
        val sentryDsn = when {
            isAutomotiveBuild -> secretProperties.getProperty("sentryAutomotiveDsn", "").ifBlank { sentryAndroidDsn }
            isWearBuild -> secretProperties.getProperty("sentryWearDsn", "").ifBlank { sentryAndroidDsn }
            isTvBuild -> secretProperties.getProperty("sentryTvDsn", "").ifBlank { sentryAndroidDsn }
            else -> sentryAndroidDsn
        }
        set("pocketcastsSentryDsn", sentryDsn)
        set("googleSignInServerClientId", secretProperties.getProperty("googleSignInServerClientId", ""))
        set("measureBuildsEnabled", secretProperties.getProperty("measureBuildsEnabled", ""))
        set("appsMetricsToken", secretProperties.getProperty("appsMetricsToken", ""))
        set("encryptionKey", secretProperties.getProperty("encryption_key", ""))
        set("appSecret", secretProperties.getProperty("app_secret", ""))
        set("metaAppId", secretProperties.getProperty("metaAppId", ""))
<<<<<<< HEAD
        // Sentry release-lane credentials (see root build.gradle.kts aurisSentry* state machine):
        // delivered to findProperty through these root extras, never through the environment.
        set("sentryAuthToken", secretProperties.getProperty("sentryAuthToken", ""))
        set("sentryOrg", secretProperties.getProperty("sentryOrg", ""))
        set("sentryAndroidProject", secretProperties.getProperty("sentryAndroidProject", ""))
        set("sentryAutomotiveProject", secretProperties.getProperty("sentryAutomotiveProject", ""))
        set("sentryWearProject", secretProperties.getProperty("sentryWearProject", ""))
        set("sentryTvProject", secretProperties.getProperty("sentryTvProject", ""))
=======
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
    }
}
