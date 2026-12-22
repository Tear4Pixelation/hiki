import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

/*
 * Vendored copy of io.github.huarangmeng:latex-parser 1.7.5 and latex-base 1.7.5 (MIT, see LICENSE and README.md),
 * built for every Hiki target. Upstream publishes no linuxX64 or mingwX64 artifact, and the native server needs the
 * parser to write MathML for published pages (docs/publish.md §4.2). The packages are relocated from `com.hrm.latex`
 * to `io.hiki.latex` so the copy never clashes with the published parser the app's renderer depends on.
 */
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
    jvmToolchain(21)

    jvm()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask { enabled = false }
        }
        nodejs()
    }

    android {
        namespace = "io.hiki.latex"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    linuxX64()
    mingwX64()
}
