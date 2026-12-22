plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kotlin.multiplatform.library) apply false
}

// The release version (docs/deploy.md, "Version scheme"): YY.MM.batch.patch, all four parts. SERVER_VERSION in
// HikiModule.kt is its single source; the server's release archive, the desktop package and the Android version read it
// from here (`rootProject.extra["hikiVersion"]`).
val hikiVersion: String = Regex("""const val SERVER_VERSION: String = "([^"]+)"""")
    .find(file("server/src/commonMain/kotlin/io/hiki/server/HikiModule.kt").readText())?.groupValues?.get(1)
    ?: error("SERVER_VERSION not found in HikiModule.kt")
extra["hikiVersion"] = hikiVersion

// The release's date (docs/update-flow.md §4.1), next to SERVER_VERSION and bumped with it: "x days out of date".
val hikiReleaseDate: String = Regex("""const val SERVER_RELEASE_DATE: String = "(\d{4}-\d{2}-\d{2})"""")
    .find(file("server/src/commonMain/kotlin/io/hiki/server/HikiModule.kt").readText())?.groupValues?.get(1)
    ?: error("SERVER_RELEASE_DATE (yyyy-mm-dd) not found in HikiModule.kt")
extra["hikiReleaseDate"] = hikiReleaseDate

// Test JVMs keep their temporary files (data directories, SQLite's unpacked native libraries, one set per forked JVM)
// in build/test-tmp/<task> instead of /tmp, which is RAM-backed and filled up with what killed or crashed test JVMs
// never deleted (2026-11-19). Each run starts with an empty directory.
subprojects {
    tasks.withType<Test>().configureEach {
        val testTemporaryDirectory = layout.buildDirectory.dir("test-tmp/$name").get().asFile
        systemProperty("java.io.tmpdir", testTemporaryDirectory.absolutePath)
        doFirst {
            testTemporaryDirectory.deleteRecursively()
            testTemporaryDirectory.mkdirs()
        }
    }
}

// The advisory scan (deploy.md, "Dependencies (D7)") reads gradle.lockfile: `-Phiki.lockDependencies --write-locks`
// writes one per project from the resolved graph. Normal builds don't lock, so adding a dependency needs no extra step.
if (providers.gradleProperty("hiki.lockDependencies").isPresent) {
    allprojects {
        dependencyLocking { lockAllConfigurations() }
    }
}
