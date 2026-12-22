plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.tylermolamphy.classicassistant"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    val versionCodeProp  = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
    val keystorePath     = System.getenv("KEYSTORE_PATH")
    val keystorePassword = System.getenv("KEYSTORE_PASSWORD")
    val keyAliasProp     = System.getenv("KEY_ALIAS")
    val keyPasswordProp  = System.getenv("KEY_PASSWORD")

    defaultConfig {
        applicationId = "net.molamphy.tyler.classicassistant"
        minSdk = 26
        targetSdk = 35
        versionCode = versionCodeProp
        // Prereleases are named after their tag
        versionName = System.getenv("VERSION_NAME") ?: "1.6"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystorePath != null && keystorePassword != null &&
            keyAliasProp != null && keyPasswordProp != null) {
            create("release") {
                storeFile     = file(keystorePath)
                storePassword = keystorePassword
                keyAlias      = keyAliasProp
                keyPassword   = keyPasswordProp
            }
        }
    }

    buildTypes {
        release {
            // signingConfig is null when env vars are absent (local/PR builds); that's intentional.
            // CI sets all four env vars and gets a properly signed APK.
            signingConfig = signingConfigs.findByName("release")
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // Lets code that only logs run in plain JUnit tests
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            // Asks the real model, which needs a key and costs a little
            if (System.getenv("OPENROUTER_API_KEY").isNullOrBlank()) it.exclude("**/SharedTextLiveTest*")
        }
    }

    lint {
        // Suppress internal lint crash in NonNullableMutableLiveDataDetector (AGP tooling bug)
        disable += "NullSafeMutableLiveData"
        abortOnError = false
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.compose.material:material-icons-core")
    implementation("io.coil-kt.coil3:coil-compose:3.1.0")

    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
