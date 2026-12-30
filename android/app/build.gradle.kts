plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.projectshii.assistant"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.projectshii.assistant"
        minSdk = 29
        targetSdk = 35
        versionCode = 10
        versionName = "0.4.1"
    }

    buildFeatures {
        compose = true
    }

    signingConfigs {
        create("shii") {
            storeFile = rootProject.file("shii-signing.jks")
            storePassword = "shii-public-key"
            keyAlias = "shii"
            keyPassword = "shii-public-key"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("shii")
        }
        release {
            signingConfig = signingConfigs.getByName("shii")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.4")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
