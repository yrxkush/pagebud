plugins {
    id("com.android.application")
}

val releaseKey = providers.environmentVariable("FOLIO_SIGNING_STORE")
android {
    namespace = "app.folio"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.folio"
        providers.gradleProperty("pagebudAbi").orNull?.let { abi ->
            require(abi in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86"))
            ndk.abiFilters.add(abi)
        }
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "1.2.0"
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
        // The standalone APK serves all four ABIs. Extract only the device ABI on install.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/DEPENDENCIES")
    }
}

dependencies {
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("org.opencv:opencv:4.12.0")
    listOf("camera-camera2", "camera-lifecycle", "camera-view").forEach {
        implementation("androidx.camera:$it:1.4.2")
    }
    constraints {
        listOf("bcprov", "bcpkix", "bcutil").forEach { module ->
            implementation("org.bouncycastle:${module}-jdk15to18:1.87") {
                because("Use the current security release of PDFBox Android's cryptography dependencies")
            }
        }
    }
}
