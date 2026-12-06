plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ghRepo = (project.findProperty("ghRepo") as String?) ?: ""
val vCode = (project.findProperty("vCode") as String?)?.toIntOrNull() ?: 1

android {
    namespace = "pl.piloty"
    compileSdk = 34

    defaultConfig {
        applicationId = "pl.piloty.remote"
        minSdk = 24
        targetSdk = 34
        versionCode = vCode
        versionName = "1.$vCode"
        buildConfigField("String", "GH_REPO", "\"$ghRepo\"")
    }

    // Stały klucz w repo: kolejne wersje instalują się jako aktualizacja bez odinstalowania.
    signingConfigs {
        create("piloty") {
            storeFile = file("piloty.jks")
            storePassword = "piloty123"
            keyAlias = "piloty"
            keyPassword = "piloty123"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("piloty")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("piloty")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    kotlinOptions { jvmTarget = "17" }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
