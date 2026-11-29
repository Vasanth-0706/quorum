import java.util.Properties

plugins {
    id("com.android.application") version "9.5.3"
}

// The device key is compiled in from the git-ignored reader.properties, like secrets.h of the sketches.
val reader = Properties().apply {
    val file = rootProject.file("reader.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "com.quorum.reader"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.quorum.reader"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "DEVICE_KEY", "\"${reader.getProperty("deviceKey", "")}\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // org.json is only a stub in the unit-test android.jar
    testImplementation("org.json:json:20240303")
}
