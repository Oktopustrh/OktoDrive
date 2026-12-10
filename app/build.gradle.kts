plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "no.oktodrive.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig { applicationId = "no.oktodrive.ts"; minSdk = 24; targetSdk = 35; versionCode = 1061; versionName = "0.3.31"; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    testBuildType = "release"
    buildFeatures { buildConfig = true }
    val testPassword = System.getenv("OKTODRIVE_TS_TEST_PASSWORD").orEmpty()
    require(testPassword.isEmpty() || testPassword.matches(Regex("[0-9]{4,16}"))) { "Invalid test password format" }
    defaultConfig { buildConfigField("String", "TEST_SERVER_PASSWORD", "\"$testPassword\"") }
    defaultConfig { buildConfigField("String", "LOG_ENDPOINT", "\"https://script.google.com/macros/s/AKfycbx08HtuIzhKyWaqIjs9ss-9rK1ImW6uxy94y-kUCDR-CW0dOSzy3vdz14PnYZ0-s3AjkQ/exec\"") }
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
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("com.iqiyi.xcrash:xcrash-android-lib:3.1.0")
    implementation("com.github.manevolent:ts3j:1.0.3")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
