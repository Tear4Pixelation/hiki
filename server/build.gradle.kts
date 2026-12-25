import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

// Official SQLite amalgamation, compiled into the native executables so they need no system
// libsqlite3.so / sqlite3.dll. SQLDelight's native driver (SQLiter) declares the sqlite3_* functions
// but neither bundles nor links SQLite. Version and SHA3-256 from https://www.sqlite.org/download.html.
val sqliteAmalgamationUrl = "https://www.sqlite.org/2026/sqlite-amalgamation-3540100.zip"
val sqliteAmalgamationSha3 = "92281c86e2957f9b9305890f9ac04204caa7b677cc868dc326d942689df28e30"
val sqliteSourceDirectory = layout.buildDirectory.dir("sqlite-amalgamation").get().asFile

val downloadSqliteAmalgamation = tasks.register("downloadSqliteAmalgamation") {
    val sourceDirectory = sqliteSourceDirectory
    val downloadUrl = sqliteAmalgamationUrl
    val expectedHash = sqliteAmalgamationSha3
    inputs.property("url", downloadUrl)
    outputs.dir(sourceDirectory)
    doLast {
        val zipBytes = URI(downloadUrl).toURL().readBytes()
        val actualHash = MessageDigest.getInstance("SHA3-256").digest(zipBytes).joinToString("") { "%02x".format(it) }
        check(actualHash == expectedHash) { "SQLite amalgamation hash mismatch: $actualHash" }
        sourceDirectory.mkdirs()
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.filter { !it.isDirectory }.forEach { entry ->
                sourceDirectory.resolve(entry.name.substringAfterLast('/')).writeBytes(zip.readBytes())
            }
        }
    }
}

// Compile-time options for the bundled SQLite (same spirit as androidx.sqlite's bundled driver).
val sqliteCompilerOptions = listOf(
    "-O2",
    "-DSQLITE_THREADSAFE=1",
    "-DSQLITE_DEFAULT_WAL_SYNCHRONOUS=1",
    "-DSQLITE_DQS=0",
    "-DSQLITE_OMIT_LOAD_EXTENSION",
    "-DSQLITE_OMIT_DEPRECATED",
    "-DSQLITE_ENABLE_FTS5",
)

// TEMPORARY: locates the Kotlin/Native distribution and its LLVM in ~/.konan (Linux x64 build host only).
// A production build would read these from the Kotlin Gradle plugin instead of hard-coding the layout.
val konanHome = File(System.getProperty("user.home"), ".konan")
val kotlinNativeDistribution = konanHome.resolve("kotlin-native-prebuilt-linux-x86_64-${libs.versions.kotlin.get()}")

/** Compiles the SQLite amalgamation into lib<dir>/libsqlite3.a with Kotlin/Native's clang for [konanTarget]. */
fun registerSqliteStaticLibrary(konanTarget: String, taskSuffix: String): Pair<TaskProvider<*>, File> {
    val outputDirectory = layout.buildDirectory.dir("sqlite-static/$konanTarget").get().asFile
    val sourceFile = sqliteSourceDirectory.resolve("sqlite3.c")
    val runKonan = kotlinNativeDistribution.resolve("bin/run_konan")
    val dependenciesDirectory = konanHome.resolve("dependencies")
    val compilerOptions = sqliteCompilerOptions
    val task = tasks.register("buildSqliteStaticLibrary$taskSuffix") {
        dependsOn(downloadSqliteAmalgamation)
        dependsOn(tasks.matching { it.name == "downloadKotlinNativeDistribution" })
        inputs.file(sourceFile)
        inputs.property("options", compilerOptions)
        outputs.dir(outputDirectory)
        doLast {
            outputDirectory.mkdirs()
            val objectFile = outputDirectory.resolve("sqlite3.o")
            val compileCommand = listOf(runKonan.absolutePath, "clang", "clang", konanTarget, "-c") +
                compilerOptions + listOf(sourceFile.absolutePath, "-o", objectFile.absolutePath)
            check(ProcessBuilder(compileCommand).inheritIO().start().waitFor() == 0) { "SQLite compile failed" }
            val llvmArchiver = dependenciesDirectory.listFiles().orEmpty()
                .filter { it.name.startsWith("llvm-") }
                .map { it.resolve("bin/llvm-ar") }
                .first { it.exists() }
            val archive = outputDirectory.resolve("libsqlite3.a")
            archive.delete()
            val archiveCommand = listOf(llvmArchiver.absolutePath, "rcs", archive.absolutePath, objectFile.absolutePath)
            check(ProcessBuilder(archiveCommand).inheritIO().start().waitFor() == 0) { "llvm-ar failed" }
        }
    }
    return task to outputDirectory
}

// libsodium for the native server's XChaCha20-Poly1305 (sealed feed cursors, accounts.md A18), Argon2id and SHA-256
// (accounts.md A1-A3), built from its official release and linked statically, like SQLite. libsodium-1.0.22.tar.gz's
// minisign signature was verified against libsodium's public key (RWQf6LRCGA9i53mlYecO4IzT51TGPpvWucNSCh1CBM0QTaLn73Y7GFO3)
// on 2026-11-16; its SHA3-256 is pinned here. The portable C implementations only (no assembly, no CPU-specific
// intrinsics): fewer build flags mean fewer ways to get them wrong. Argon2id's reference block function is slower than
// the AVX2 one, which only makes a login cost a little more CPU (A1's parameters are fixed, not tuned to a time).
val libsodiumVersion = "1.0.22"
val libsodiumUrl = "https://download.libsodium.org/libsodium/releases/libsodium-$libsodiumVersion.tar.gz"
val libsodiumSha3 = "6c2474ec13b9dcf27d4f545629f84e403fd16d69dd8c8fbb6d5bde53096ce74d"
val libsodiumArchive = layout.buildDirectory.file("libsodium/libsodium-$libsodiumVersion.tar.gz").get().asFile
val libsodiumSourceRoot = layout.buildDirectory.dir("libsodium/source").get().asFile

val downloadLibsodium = tasks.register("downloadLibsodium") {
    val archive = libsodiumArchive
    val downloadUrl = libsodiumUrl
    val expectedHash = libsodiumSha3
    inputs.property("url", downloadUrl)
    outputs.file(archive)
    doLast {
        val bytes = URI(downloadUrl).toURL().readBytes()
        val actualHash = MessageDigest.getInstance("SHA3-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(actualHash == expectedHash) { "libsodium archive hash mismatch: $actualHash" }
        archive.parentFile.mkdirs()
        archive.writeBytes(bytes)
    }
}

val extractLibsodium = tasks.register<Sync>("extractLibsodium") {
    dependsOn(downloadLibsodium)
    from(tarTree(resources.gzip(libsodiumArchive)))
    into(libsodiumSourceRoot)
}

/** Preprocessor flags of the portable build, per target family (cf. libsodium's build.zig). */
val libsodiumCommonFlags = listOf(
    "-O2", "-fno-strict-aliasing", "-fno-strict-overflow", "-fwrapv",
    "-DSODIUM_STATIC=1", "-DCONFIGURED=1", "-DNATIVE_LITTLE_ENDIAN=1", "-DHAVE_INTTYPES_H=1", "-DHAVE_STDINT_H=1", "-DHAVE_TI_MODE=1",
)
val libsodiumLinuxFlags = listOf(
    "-D_GNU_SOURCE=1", "-DHAVE_PTHREAD=1", "-DHAVE_SYS_MMAN_H=1", "-DHAVE_MMAP=1", "-DHAVE_MPROTECT=1", "-DHAVE_MLOCK=1",
    "-DHAVE_MADVISE=1", "-DHAVE_SYSCONF=1", "-DHAVE_POSIX_MEMALIGN=1", "-DHAVE_CLOCK_GETTIME=1", "-DHAVE_NANOSLEEP=1",
    "-DHAVE_WEAK_SYMBOLS=1", "-DHAVE_SYS_PARAM_H=1", "-DHAVE_RAISE=1", "-DHAVE_GETPID=1",
)

/** Compiles libsodium's C sources into lib<dir>/libsodium.a with Kotlin/Native's clang for [konanTarget]. */
fun registerLibsodiumStaticLibrary(konanTarget: String, taskSuffix: String): Pair<TaskProvider<*>, File> {
    val outputDirectory = layout.buildDirectory.dir("libsodium-static/$konanTarget").get().asFile
    val sourceRoot = libsodiumSourceRoot.resolve("libsodium-$libsodiumVersion")
    val runKonan = kotlinNativeDistribution.resolve("bin/run_konan")
    val dependenciesDirectory = konanHome.resolve("dependencies")
    val flags = libsodiumCommonFlags + if (konanTarget.startsWith("linux")) libsodiumLinuxFlags else emptyList()
    val task = tasks.register("buildLibsodiumStaticLibrary$taskSuffix") {
        dependsOn(extractLibsodium)
        dependsOn(tasks.matching { it.name == "downloadKotlinNativeDistribution" })
        inputs.dir(libsodiumSourceRoot)
        inputs.property("flags", flags)
        outputs.dir(outputDirectory)
        doLast {
            val library = sourceRoot.resolve("src/libsodium")
            // configure would write version.h; the release ships the same file pre-generated for MSVC.
            sourceRoot.resolve("builds/msvc/version.h").copyTo(library.resolve("include/sodium/version.h"), overwrite = true)
            val sources = library.walkTopDown().filter { it.isFile && it.extension == "c" }.sortedBy { it.path }.toList()
            outputDirectory.deleteRecursively()
            outputDirectory.mkdirs()
            // clang -c writes <name>.o into its working directory: compile in batches whose file names are unique.
            val batches = ArrayList<MutableList<File>>()
            for (source in sources) {
                val batch = batches.firstOrNull { batch -> batch.none { it.name == source.name } } ?: ArrayList<File>().also(batches::add)
                batch += source
            }
            val includes = listOf("-I${library.resolve("include").absolutePath}", "-I${library.resolve("include/sodium").absolutePath}")
            batches.forEachIndexed { index, batch ->
                val batchDirectory = outputDirectory.resolve("batch-$index").apply { mkdirs() }
                val command = listOf(runKonan.absolutePath, "clang", "clang", konanTarget, "-c") + flags + includes + batch.map { it.absolutePath }
                val process = ProcessBuilder(command).directory(batchDirectory).inheritIO().start()
                check(process.waitFor() == 0) { "libsodium compile failed (batch $index)" }
            }
            val llvmArchiver = dependenciesDirectory.listFiles().orEmpty()
                .filter { it.name.startsWith("llvm-") }
                .map { it.resolve("bin/llvm-ar") }
                .first { it.exists() }
            val objects = outputDirectory.walkTopDown().filter { it.isFile && it.extension == "o" }.map { it.absolutePath }.toList()
            val archive = outputDirectory.resolve("libsodium.a")
            val archiveCommand = listOf(llvmArchiver.absolutePath, "rcs", archive.absolutePath) + objects
            check(ProcessBuilder(archiveCommand).inheritIO().start().waitFor() == 0) { "llvm-ar failed" }
        }
    }
    return task to outputDirectory
}

// Kotlin/Native memory options (https://kotlinlang.org/docs/native-binary-options.html), measured with
// scripts/measure.sh (20k POSTs + 10 clients pulling everything back). Every allocating thread holds one
// allocator page per small-object size class, and CIO runs on up to 64 Dispatchers.IO threads: with the default
// 128 KiB pages that was ~200 MB of mostly empty pages under load. 8 KiB pages: peak 48 MB, no throughput loss.
// Not kept (no gain or worse): latin1Strings, gc=pmcs, gcMarkSingleThreaded, pagedAllocator=false, -Xallocator=std.
val nativeMemoryBinaryOptions = mapOf("fixedBlockPageSize" to "8")

// The served sign-in pages' static files (docs/ui-login.md "Delivery"): the stylesheet, the one first-party script and
// the app's own font files, embedded as base64 chunks in generated common Kotlin. Kotlin/Native has no classpath
// resources, and the server must run from a single file; nothing is built with Node or any other tool. Chunks stay
// under the JVM's 65,535-byte limit for one string constant.
val authAssetsOutput = layout.buildDirectory.dir("generated/authAssets/kotlin").get().asFile
val authAssetSources = linkedMapOf(
    "hiki-auth.css" to file("src/commonMain/web/hiki-auth.css"),
    "hiki.js" to file("src/commonMain/web/hiki.js"),
    // Inter as one variable file (wght 100–900, built by hiki/tools/fonts), as in the app.
    "inter-variable.ttf" to file("../app/src/commonMain/composeResources/font/inter_variable.ttf"),
    "jetbrains-mono-400.ttf" to file("../app/src/commonMain/composeResources/font/jetbrains_mono_regular.ttf"),
    // Published pages' math font (docs/publish.md §4.2; GUST Font License, see fonts/latinmodern-math-LICENSE.txt).
    "latinmodern-math.woff2" to file("src/commonMain/web/fonts/latinmodern-math.woff2"),
    // The server admin panel's own stylesheet and one script (docs/ui-admin.md; served under /admin/assets/ by AdminAssets).
    "hiki-admin.css" to file("src/commonMain/web/hiki-admin.css"),
    "hiki-admin.js" to file("src/commonMain/web/hiki-admin.js"),
    // Not served: the common-password list (see src/commonMain/data/common-passwords.SOURCE.txt), read by PasswordPolicy.
    "common-passwords.txt" to file("src/commonMain/data/common-passwords.txt"),
)
val generateAuthAssets = tasks.register("generateAuthAssets") {
    val sources = authAssetSources
    val outputDirectory = authAssetsOutput
    inputs.files(sources.values)
    inputs.property("names", sources.keys.toList())
    outputs.dir(outputDirectory)
    doLast {
        val packageDirectory = outputDirectory.resolve("io/hiki/server/accounts")
        outputDirectory.deleteRecursively()
        packageDirectory.mkdirs()
        val chunkSize = 60_000
        val objects = ArrayList<Pair<String, String>>()
        sources.entries.forEachIndexed { index, (name, source) ->
            val encoded = Base64.getEncoder().encodeToString(source.readBytes())
            val objectName = "AuthAsset$index"
            objects += name to objectName
            val chunks = encoded.chunked(chunkSize).joinToString(",\n") { "        \"$it\"" }
            packageDirectory.resolve("$objectName.kt").writeText(
                "// GENERATED by :server:generateAuthAssets from ${source.name}; do not edit.\n" +
                    "package io.hiki.server.accounts\n\n" +
                    "internal object $objectName {\n    val base64: Array<String> = arrayOf(\n$chunks,\n    )\n}\n",
            )
        }
        val entries = objects.joinToString("\n") { (name, objectName) -> "        \"$name\" -> $objectName.base64" }
        packageDirectory.resolve("GeneratedAuthAssets.kt").writeText(
            "// GENERATED by :server:generateAuthAssets; do not edit.\n" +
                "package io.hiki.server.accounts\n\n" +
                "/** The served pages' static files as base64 chunks, by published name (see [AuthAssets]). */\n" +
                "internal object GeneratedAuthAssets {\n" +
                "    val names: List<String> = listOf(${objects.joinToString(", ") { "\"${it.first}\"" }})\n\n" +
                "    fun base64(name: String): Array<String>? = when (name) {\n$entries\n        else -> null\n    }\n}\n",
        )
    }
}

kotlin {
    jvmToolchain(21)

    // JVM target: fallback (and for running the server in-process inside the desktop app).
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        binaries {
            executable {
                mainClass.set("io.hiki.server.MainKt")
            }
        }
    }

    // Native targets: standalone executables without a JVM (much lower RSS). mingwX64 is
    // cross-compiled from Linux by Kotlin/Native's bundled toolchain.
    linuxX64 {
        // Real-browser test 2026-11-27: the lazy-nudge TimeMark crash showed only in the optimized release binary;
        // `:server:linuxX64ReleaseTest` runs the common tests in a release-built test binary (a ~8 min link). On demand
        // only: it exists only when named on the command line, so allTests/check never pull it in; docs/deploy.md
        // lists it before a deploy with socket or timing changes.
        if (gradle.startParameter.taskNames.any { it.endsWith("linuxX64ReleaseTest") }) {
            binaries.test("release", listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
            testRuns.create("release") {
                setExecutionSourceFrom(binaries.getTest("release", org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
            }
        }
    }
    mingwX64()

    targets.withType<KotlinNativeTarget>().configureEach {
        binaries {
            executable {
                entryPoint = "io.hiki.server.main"
                baseName = "hiki-server"
            }
        }
        // SQLiter (SQLDelight's native driver) declares sqlite3_* but links no SQLite: link our static
        // build so the executables need no libsqlite3.so / sqlite3.dll at runtime.
        val (sqliteTask, sqliteLibraryDirectory) = registerSqliteStaticLibrary(
            konanTarget.name,
            name.replaceFirstChar { it.uppercase() },
        )
        // libsodium (sealed feed cursors, password hashes): the bindings declare their functions themselves (no headers needed to
        // compile); the static library is built from the signed release and linked into the executables.
        compilations.getByName("main").cinterops.create("sodium") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/sodium.def"))
        }
        val (sodiumTask, sodiumLibraryDirectory) = registerLibsodiumStaticLibrary(
            konanTarget.name,
            name.replaceFirstChar { it.uppercase() },
        )
        val isWindows = konanTarget.name.startsWith("mingw")
        binaries.all {
            binaryOptions.putAll(nativeMemoryBinaryOptions)
            linkerOpts("-L${sqliteLibraryDirectory.absolutePath}", "-lsqlite3")
            linkerOpts("-L${sodiumLibraryDirectory.absolutePath}", "-lsodium")
            // libsodium's Windows randombytes uses RtlGenRandom (advapi32).
            if (isWindows) linkerOpts("-ladvapi32")
            linkTaskProvider.configure { dependsOn(sqliteTask, sodiumTask) }
        }
    }

    sourceSets {
        all {
            languageSettings.optIn("kotlin.time.ExperimentalTime")
        }
        commonMain {
            kotlin.srcDir(generateAuthAssets)
        }
        commonMain.dependencies {
            // Same apply, validation and conflict rule as the clients (docs/operations.md §7).
            implementation(project(":core"))
            // The vendored LaTeX parser, for MathML on published pages (docs/publish.md §4.2): the server only, never the app.
            implementation(project(":latexparser"))
            // CIO rather than Netty: pure-Kotlin, coroutine-based, no extra dependencies, and the only
            // Ktor server engine that also runs on Kotlin/Native. RAM is a hard budget for the server.
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            implementation(libs.ktor.server.content.negotiation)
            implementation(libs.ktor.server.body.limit)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.sqldelight.runtime)
            // M9.8: the Client ID Metadata Document fetch (accounts/ClientMetadataFetcher.kt), one engine per platform below.
            implementation(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.ktor.server.test.host)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.websockets)
        }
        jvmMain.dependencies {
            implementation(libs.sqldelight.sqlite.driver)
            // XChaCha20-Poly1305 (sealed feed cursors, accounts.md A18); the native targets use libsodium.
            implementation(libs.tink)
            // Argon2id password hashes (accounts.md A1); the native targets use libsodium's crypto_pwhash.
            implementation(libs.bouncycastle.provider)
            runtimeOnly(libs.slf4j.simple)
            // The JDK's HttpClient (TLS and hostname checks of the JDK) for the metadata document fetch.
            implementation(libs.ktor.client.java)
        }
        jvmTest {
            // The app's move client (Compose-free), for MoveClientEndToEndTest: the real HttpMoveBackend against this server.
            kotlin.srcDir("../app/src/moveClient/kotlin")
        }
        jvmTest.dependencies {
            // End-to-end sync: the real client (storage's SyncClient and SQLite store) against this server.
            implementation(project(":storage"))
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.kotlinx.coroutines.test)
        }
        nativeMain.dependencies {
            implementation(libs.sqldelight.native.driver)
        }
        // The metadata document fetch: Ktor's Curl engine links libcurl, nghttp2 and OpenSSL statically (Ktor's own
        // build; the binary then needs only libz.so.1 more, and a CA bundle at run time, see ClientMetadataFetcher).
        linuxX64Main.dependencies {
            implementation(libs.ktor.client.curl)
        }
        // WinHttp: the system's winhttp.dll and certificate store, nothing bundled.
        mingwX64Main.dependencies {
            implementation(libs.ktor.client.winhttp)
        }
    }
}

// Convergence simulation (docs/operations.md §9): 200 seeds in the normal jvmTest run; `-Phiki.simulation.seeds=N`
// and `-Phiki.simulation.firstSeed=S` override it. `:server:convergenceSimulation` runs 5,000 seeds on its own.
val simulationSeeds = providers.gradleProperty("hiki.simulation.seeds")
val simulationFirstSeed = providers.gradleProperty("hiki.simulation.firstSeed")
// R5.2 (docs/rtc-r5.md §9): the simulations reset blocks past this many state bytes (soft; hard at 4×); default 48.
val simulationReseedBytes = providers.gradleProperty("hiki.sim.reseedBytes")
tasks.withType<Test>().configureEach {
    simulationReseedBytes.orNull?.let { systemProperty("hiki.sim.reseedBytes", it) }
}
tasks.named<Test>("jvmTest") {
    simulationSeeds.orNull?.let { systemProperty("hiki.simulation.seeds", it) }
    simulationFirstSeed.orNull?.let { systemProperty("hiki.simulation.firstSeed", it) }
}
tasks.register<Test>("convergenceSimulation") {
    description = "Runs the sync convergence simulation with 5,000 seeds."
    group = "verification"
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    javaLauncher.set(jvmTest.javaLauncher)
    filter.includeTestsMatching("io.hiki.server.sync.ConvergenceSimulationTest")
    systemProperty("hiki.simulation.seeds", simulationSeeds.getOrElse("5000"))
    simulationFirstSeed.orNull?.let { systemProperty("hiki.simulation.firstSeed", it) }
    testLogging { showStandardStreams = true }
    outputs.upToDateWhen { false }
}

// M8.3 leak suites (docs/accounts.md A35): the filtered sync simulation runs 200 seeds in the normal jvmTest run;
// `-Phiki.filtered.seeds=N` / `-Phiki.filtered.firstSeed=S` override it, `:server:filteredSyncSimulation` runs 5,000.
// `-Phiki.equivalence.seeds=N` sets the fast-path equivalence seeds (default 8).
val filteredSeeds = providers.gradleProperty("hiki.filtered.seeds")
val filteredFirstSeed = providers.gradleProperty("hiki.filtered.firstSeed")
val equivalenceSeeds = providers.gradleProperty("hiki.equivalence.seeds")
tasks.named<Test>("jvmTest") {
    filteredSeeds.orNull?.let { systemProperty("hiki.filtered.seeds", it) }
    filteredFirstSeed.orNull?.let { systemProperty("hiki.filtered.firstSeed", it) }
    equivalenceSeeds.orNull?.let { systemProperty("hiki.equivalence.seeds", it) }
}
tasks.register<Test>("filteredSyncSimulation") {
    description = "Runs the filtered sync simulation (several principals, access changes) with 5,000 seeds."
    group = "verification"
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    javaLauncher.set(jvmTest.javaLauncher)
    filter.includeTestsMatching("io.hiki.server.sync.FilteredSyncSimulationTest")
    systemProperty("hiki.filtered.seeds", filteredSeeds.getOrElse("5000"))
    filteredFirstSeed.orNull?.let { systemProperty("hiki.filtered.firstSeed", it) }
    testLogging { showStandardStreams = true }
    outputs.upToDateWhen { false }
}

// Pre-deploy runs split across cores: `-Phiki.simulation.batches=K` registers convergenceSimulation1..K and
// filteredSyncSimulation1..K, each with its share of the 5,000 seeds (or `hiki.simulation.seeds` / `hiki.filtered.seeds`)
// as a seed range of its own; `convergenceSimulationBatches` and `filteredSyncSimulationBatches` run them, in parallel
// (one Gradle run, `--max-workers` >= K). Read each batch's "… simulation: N seeds from S" line for the totals.
val simulationBatches = providers.gradleProperty("hiki.simulation.batches").orNull?.toInt()
if (simulationBatches != null) {
    require(simulationBatches in 1..64) { "hiki.simulation.batches must be 1..64" }
    fun registerSimulationBatches(taskPrefix: String, testClass: String, seedsProperty: String, firstSeedProperty: String, totalSeeds: Int, firstSeed: Int) {
        val batchTasks = (1..simulationBatches).mapNotNull { batch ->
            val batchStart = firstSeed + totalSeeds * (batch - 1) / simulationBatches
            val batchEnd = firstSeed + totalSeeds * batch / simulationBatches
            if (batchEnd <= batchStart) return@mapNotNull null
            tasks.register<Test>("$taskPrefix$batch") {
                description = "Runs seeds $batchStart until $batchEnd of $testClass."
                group = "verification"
                val jvmTest = tasks.named<Test>("jvmTest").get()
                testClassesDirs = jvmTest.testClassesDirs
                classpath = jvmTest.classpath
                javaLauncher.set(jvmTest.javaLauncher)
                filter.includeTestsMatching(testClass)
                systemProperty(seedsProperty, (batchEnd - batchStart).toString())
                systemProperty(firstSeedProperty, batchStart.toString())
                testLogging { showStandardStreams = true }
                outputs.upToDateWhen { false }
            }
        }
        tasks.register("${taskPrefix}Batches") {
            description = "Runs all $simulationBatches batches of $testClass."
            group = "verification"
            dependsOn(batchTasks)
        }
    }
    registerSimulationBatches(
        "convergenceSimulation", "io.hiki.server.sync.ConvergenceSimulationTest", "hiki.simulation.seeds", "hiki.simulation.firstSeed",
        simulationSeeds.getOrElse("5000").toInt(), simulationFirstSeed.getOrElse("1").toInt(),
    )
    registerSimulationBatches(
        "filteredSyncSimulation", "io.hiki.server.sync.FilteredSyncSimulationTest", "hiki.filtered.seeds", "hiki.filtered.firstSeed",
        filteredSeeds.getOrElse("5000").toInt(), filteredFirstSeed.getOrElse("1").toInt(),
    )
}

// The release archive (docs/deploy.md "Quick start"): `hiki-server-<version>-linux-x64.tar.gz` with the native binary,
// the web app in `web/` (found next to the binary at run time, no HIKI_WEB_DIR needed), the sample Caddyfile, the
// systemd unit, the Dockerfile and compose.yaml (the container is built from the extracted archive) and the
// third-party notices. The version is SERVER_VERSION's. The web app is `:app`'s verified production bundle, or a
// bundle already built elsewhere with `-Phiki.release.webDir=<absolute dir>` (skips the app build).
val serverVersion: String = rootProject.extra["hikiVersion"] as String
val releaseWebDirectory = providers.gradleProperty("hiki.release.webDir")
tasks.register<Tar>("releaseArchiveLinuxX64") {
    description = "Packs hiki-server-<version>-linux-x64.tar.gz (binary, web app, Caddyfile, systemd unit, container files, hiki-setup) and puts hiki-setup next to it."
    group = "distribution"
    val releaseName = "hiki-server-$serverVersion-linux-x64"
    val releaseBinary = kotlin.targets.getByName<KotlinNativeTarget>("linuxX64").binaries
        .getExecutable(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)
    dependsOn(releaseBinary.linkTaskProvider)
    val webDirectory = releaseWebDirectory.orNull?.let(::file) ?: rootProject.file("app/build/dist/wasmJs/productionExecutable")
    // Made by tools/spelling-web/package.mjs --out build/spelling-web, never in git.
    val spellingDirectory = providers.gradleProperty("hiki.release.spellingDir").orNull?.let(::file) ?: rootProject.file("build/spelling-web")
    val deployConfigurator = rootProject.file("deploy/hiki-setup")
    if (releaseWebDirectory.orNull == null) dependsOn(":app:wasmJsVerifyDistribution")
    archiveFileName.set("$releaseName.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("release"))
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    into(releaseName) {
        from(releaseBinary.outputFile) {
            rename { "hiki-server" }
            filePermissions { unix("rwxr-xr-x") }
        }
        from(rootProject.file("deploy")) {
            include("Caddyfile", "hiki.service", "hiki.container", "Dockerfile", "compose.yaml", ".dockerignore", "THIRD-PARTY-NOTICES.txt")
            filePermissions { unix("rw-r--r--") }
        }
        from(deployConfigurator) {
            filePermissions { unix("rwxr-xr-x") }
        }
        into("web") {
            from(webDirectory) { exclude("**/*.map") }
            // The web app's spelling engine and languages (docs/spellcheck.md "Web").
            from(spellingDirectory) { into("spelling") }
            filePermissions { unix("rw-r--r--") }
            dirPermissions { unix("rwxr-xr-x") }
        }
    }
    doFirst {
        check(webDirectory.resolve("index.html").exists()) { "No web app in $webDirectory (index.html missing)" }
        if (!spellingDirectory.resolve("manifest.json.br").exists()) {
            logger.warn("No spelling files in $spellingDirectory (tools/spelling-web/package.mjs): the web app will offer no spell checking.")
        }
    }
    // The deploy configurator also lands next to the archive: it is run in the archive's directory (docs/deploy.md).
    val configuratorBesideArchive = layout.buildDirectory.file("release/hiki-setup")
    outputs.file(configuratorBesideArchive)
    doLast {
        val target = configuratorBesideArchive.get().asFile
        deployConfigurator.copyTo(target, overwrite = true)
        target.setExecutable(true, false)
    }
}
