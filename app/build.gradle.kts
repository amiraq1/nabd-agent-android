import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * Release signing is opt-in and driven exclusively by environment variables, so no secret is ever
 * committed and a machine without a keystore can still build and minify a release APK.
 *
 * Provide NABD_KEYSTORE (path to the .jks), NABD_KEYSTORE_PASSWORD, NABD_KEY_ALIAS and
 * NABD_KEY_PASSWORD to produce a signed artifact.
 */
val releaseKeystore: Properties? = run {
    val storePath = System.getenv("NABD_KEYSTORE")?.trim().orEmpty()
    val storePassword = System.getenv("NABD_KEYSTORE_PASSWORD")?.trim().orEmpty()
    val alias = System.getenv("NABD_KEY_ALIAS")?.trim().orEmpty()
    val keyPassword = System.getenv("NABD_KEY_PASSWORD")?.trim().orEmpty()
    val complete = storePath.isNotEmpty() &&
        storePassword.isNotEmpty() &&
        alias.isNotEmpty() &&
        keyPassword.isNotEmpty() &&
        rootProject.file(storePath).isFile
    if (!complete) {
        null
    } else {
        Properties().apply {
            setProperty("storeFile", storePath)
            setProperty("storePassword", storePassword)
            setProperty("keyAlias", alias)
            setProperty("keyPassword", keyPassword)
        }
    }
}

android {
    namespace = "com.nabd.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nabd.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // Only registered when the environment actually supplies a keystore; otherwise the release
        // build type below stays unsigned instead of failing.
        if (releaseKeystore != null) {
            create("release") {
                storeFile = rootProject.file(releaseKeystore.getProperty("storeFile"))
                storePassword = releaseKeystore.getProperty("storePassword")
                keyAlias = releaseKeystore.getProperty("keyAlias")
                keyPassword = releaseKeystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            // Lets a debug build coexist with a release install on the same device.
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    // Chat/settings state lives in a ViewModel. Previously both artifacts reached the graph only
    // as transitive constraints, so ViewModel/SavedStateHandle were not on the compile classpath.
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
