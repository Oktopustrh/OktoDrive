plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "no.oktodrive.app"
    compileSdk = 35
    defaultConfig { applicationId = "no.oktodrive.ts"; minSdk = 26; targetSdk = 35; versionCode = 1028; versionName = "0.2.8" }
    buildFeatures { buildConfig = true }
    val testPassword = System.getenv("OKTODRIVE_TS_TEST_PASSWORD").orEmpty()
    require(testPassword.isEmpty() || testPassword.matches(Regex("[0-9]{4,16}"))) { "Invalid test password format" }
    defaultConfig { buildConfigField("String", "TEST_SERVER_PASSWORD", "\"$testPassword\"") }
    val signingPath = System.getenv("OKTODRIVE_KEYSTORE_PATH")
    if (!signingPath.isNullOrBlank()) {
        signingConfigs {
            create("persistentRelease") {
                storeFile = file(signingPath)
                storePassword = System.getenv("OKTODRIVE_STORE_PASSWORD")
                keyAlias = System.getenv("OKTODRIVE_KEY_ALIAS")
                keyPassword = System.getenv("OKTODRIVE_KEY_PASSWORD")
            }
        }
        buildTypes {
            getByName("debug") { signingConfig = signingConfigs.getByName("persistentRelease") }
            getByName("release") {
                signingConfig = signingConfigs.getByName("persistentRelease")
            }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies { implementation("com.github.manevolent:ts3j:1.0.3") }
