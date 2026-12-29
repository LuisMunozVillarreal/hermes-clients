plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.lm3labs.hermesbridge"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.lm3labs.hermesbridge"
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 22
        versionName = "3.1"
    }

    flavorDimensions += "environment"
    productFlavors {
        configureEach {
            val scheme = when (name) {
                "production" -> "hermesclients"
                "sandbox" -> "hermesclients-testing"
                else -> "hermesclients-$name"
            }
            manifestPlaceholders["workspaceScheme"] = scheme
            buildConfigField("String", "WORKSPACE_SCHEME", "\"$scheme\"")
        }
        create("production") {
            dimension = "environment"
            buildConfigField("String", "CLIENT_ENVIRONMENT", "\"production\"")
        }
        // Emulator-only identity. Never replaces either installed user app.
        create("emulator") {
            dimension = "environment"
            applicationIdSuffix = ".ci"
            versionNameSuffix = "-emulator"
            versionCode = providers.gradleProperty("bridgeCiVersionCode").orElse("1").get().toInt()
            resValue("string", "app_name", "Hermes Clients Emulator")
            buildConfigField("String", "CLIENT_ENVIRONMENT", "\"sandbox\"")
        }
        create("sandbox") {
            dimension = "environment"
            applicationIdSuffix = ".testing"
            versionNameSuffix = "-testing"
            resValue("string", "app_name", "Hermes Clients Testing")
            buildConfigField("String", "CLIENT_ENVIRONMENT", "\"sandbox\"")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

apply(from = "wireguard.gradle.kts")

dependencies {
    implementation("androidx.collection:collection:1.5.0")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.11.0")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("com.google.android.material:material:1.14.0")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.work:work-testing:2.11.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
