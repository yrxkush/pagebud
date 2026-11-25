plugins {
    id("com.android.application")
}

val releaseKey = providers.environmentVariable("FOLIO_SIGNING_STORE")
android {
    namespace = "app.folio"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.folio"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.1.0"
        testInstrumentationRunner = "app.folio.EditorChecks"
    }
    if (releaseKey.isPresent) {
        signingConfigs.create("folioRelease") {
            storeFile = file(releaseKey.get())
            storePassword = providers.environmentVariable("FOLIO_SIGNING_PASSWORD").get()
            keyAlias = "folio"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            if (releaseKey.isPresent) signingConfig = signingConfigs.getByName("folioRelease")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES")
    }
}

dependencies {
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    constraints {
        listOf("bcprov", "bcpkix", "bcutil").forEach { module ->
            implementation("org.bouncycastle:${module}-jdk15to18:1.87") {
                because("Use the current security release of PDFBox Android's cryptography dependencies")
            }
        }
    }
}
