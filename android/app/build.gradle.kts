import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.deskhand"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.deskhand"
        minSdk = 30 // AccessibilityService.takeScreenshot needs Android 11
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // Sideloaded personal app: no shrinking, signed with the debug key so `assembleRelease` installs.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // JVM unit tests only touch Android-free code; this keeps any stray android.* call harmless.
        unitTests.isReturnDefaultValues = true
    }

    lint {
        // Personal sideloaded app: lint findings are reported but never block a build.
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Coroutines: the service, run queue, scheduler and server are all coroutine-based.
    implementation(libs.kotlinx.coroutines.android)
    // JSON tree API (JsonElement) for the skill format, REST and MCP. No compiler plugin needed.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
