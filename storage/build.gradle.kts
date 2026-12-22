import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    // @Serializable account wire types of the client (no new artifact: core already applies it).
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)

    jvm()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            // TEMPORARY: no browser test runner yet (needs a headless browser with OPFS); storage logic
            // is covered by the JVM tests, which use the same SqliteHikiStore code.
            testTask { enabled = false }
        }
    }

    android {
        namespace = "io.hiki.storage"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    // The iOS app (docs/ios.md).
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(libs.androidx.sqlite)
            implementation(libs.androidx.sqlite.async)
            implementation(libs.kotlinx.coroutines.core)
            // SyncClient's HTTP transport (docs/operations.md §6.2); the engine is picked per platform below.
            api(libs.ktor.client.core)
        }
        jvmMain.dependencies {
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.ktor.client.cio)
        }
        androidMain.dependencies {
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.ktor.client.okhttp)
        }
        iosMain.dependencies {
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.ktor.client.darwin)
        }
        wasmJsMain.dependencies {
            implementation(libs.ktor.client.js)
            implementation(libs.androidx.sqlite.web)
            implementation(libs.kotlinx.browser)
            implementation(npm("hiki-sqlite-worker", layout.projectDirectory.dir("web-worker").asFile))
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
