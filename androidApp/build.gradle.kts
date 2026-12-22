plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvmToolchain(21)
}

android {
    namespace = "io.hiki.android"
    // Compose 1.13.0-beta02 AARs require compiling against API 37.1 (a minor SDK release).
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "io.hiki"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // The release version YY.MM.batch.patch (docs/deploy.md, "Version scheme"); the code is
        // YY*1000000 + MM*10000 + batch*100 + patch (26.11.1.0 -> 26110100), strictly increasing while batch and patch
        // stay below 100.
        val releaseVersion = rootProject.extra["hikiVersion"] as String
        val (year, month, batch, patch) = releaseVersion.split('.').map { part -> part.toInt() }.also { parts ->
            check(parts.size == 4 && parts[1] in 1..12 && parts[2] in 1..99 && parts[3] in 0..99) { "Version $releaseVersion isn't YY.MM.batch.patch" }
        }
        versionCode = year * 1_000_000 + month * 10_000 + batch * 100 + patch
        versionName = releaseVersion
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":app"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.ui)
}
