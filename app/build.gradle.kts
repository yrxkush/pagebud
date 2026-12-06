import com.android.build.api.variant.FilterConfiguration
import java.util.Properties

plugins {
    id("com.android.application")
}

val releaseAbis = listOf("arm64-v8a", "armeabi-v7a")
val releaseSigning = providers.fileContents(rootProject.layout.projectDirectory.file("keystore.properties"))
    .asText.orNull?.let { text -> Properties().apply { load(text.reader()) } }

android {
    namespace = "app.pagebud"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.pagebud"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "1.2.0"
        testInstrumentationRunner = "app.pagebud.EditorChecks"
    }
    releaseSigning?.let { properties ->
        signingConfigs.create("release") {
            storeFile = rootProject.file(properties.getProperty("storeFile"))
            storeType = properties.getProperty("storeType")
            storePassword = properties.getProperty("storePassword")
            keyAlias = properties.getProperty("keyAlias")
            keyPassword = properties.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }
    splits {
        abi {
            isEnable = true
            reset()
            include(*(releaseAbis + listOf("x86", "x86_64")).toTypedArray())
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    packaging {
        // Compress the native libraries in each standalone APK.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/DEPENDENCIES")
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            output.enabled.set(output.filters.any {
                it.filterType == FilterConfiguration.FilterType.ABI && it.identifier in releaseAbis
            })
        }
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        // Keep the existing universal APK for development, including x86 emulators.
        variant.outputs.forEach { output -> output.enabled.set(output.filters.isEmpty()) }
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
