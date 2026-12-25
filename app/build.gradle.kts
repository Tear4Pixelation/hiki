import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.targets.js.webpack.KotlinWebpack
import org.jetbrains.kotlin.gradle.targets.js.webpack.KotlinWebpackConfig
import org.jetbrains.kotlin.gradle.tasks.IncrementalSyncTask

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    // @Serializable accounts registry (no new artifact: core already applies it).
    alias(libs.plugins.kotlin.serialization)
}

// docs/web-load-perf.md P6: no Compose tooling data in the compiled app. Trace markers (a traceEventStart call and a
// "Name (File.kt:line)" string per composable) only serve Android Studio's system tracing with runtime-tracing, which
// Hiki doesn't use; source information only serves the Layout Inspector. Both cost download and parse on the web.
composeCompiler {
    includeTraceMarkers.set(false)
    includeSourceInformation.set(false)
}

// ---------------------------------------------------------------------------------------------------
// Spelling and grammar (tools/spelling/README.md): the engine and the data of all languages are too large for git. They
// come from <hiki.spelling.directory>/<version>, and tools/spelling/manifest.json has their version and SHA-256 sums.
// Without that directory everything still builds, and createSpellEngine() returns null; -Phiki.spelling.required=true
// makes that an error, for releases.
// ---------------------------------------------------------------------------------------------------
val spellingManifest = rootProject.layout.projectDirectory.file("tools/spelling/manifest.json")
val spellingRequired = providers.gradleProperty("hiki.spelling.required").map { it.toBoolean() }.orElse(false)
val spellingDirectory: File = run {
    val version = (JsonSlurper().parseText(providers.fileContents(spellingManifest).asText.get()) as Map<*, *>)["version"] as String
    val root = providers.gradleProperty("hiki.spelling.directory").orNull ?: "${System.getProperty("user.home")}/Documents/AppDev/nlprule/storage/hiki"
    File(root, version)
}

/** Copies the parts of the spelling data one platform needs, after checking their sums. Leaves [output] empty if there is no data. */
abstract class CollectSpelling : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    @get:Input
    abstract val directory: Property<String>

    /** The files in [directory], so the task notices when they appear or change. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val files: ConfigurableFileCollection

    @get:Input
    abstract val required: Property<Boolean>

    /** The platforms (keys of the manifest's `engine`) whose library is copied, and to which path in [output]. */
    @get:Input
    abstract val engines: MapProperty<String, String>

    /** Where in [output] the manifest and the compressed languages go. Not set: without them. */
    @get:Input
    @get:Optional
    abstract val languages: Property<String>

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun collect() {
        val target = output.get().asFile
        target.deleteRecursively()
        target.mkdirs()
        val source = File(directory.get())
        if (!source.exists()) {
            val message = "No spelling data in $source: see tools/spelling/README.md"
            if (required.get()) throw GradleException(message)
            logger.lifecycle("$message. Building without spelling.")
            return
        }
        val content = JsonSlurper().parse(manifest.get().asFile) as Map<*, *>
        val available = content["engine"] as Map<*, *>
        for ((platform, path) in engines.get()) {
            val entry = available[platform] as Map<*, *>? ?: throw GradleException("The spelling engine for $platform is missing: tools/spelling/build.py engine $platform")
            copy(entry, source, File(target, path))
        }
        val languagesPath = languages.orNull ?: return
        manifest.get().asFile.copyTo(File(target, "$languagesPath/manifest.json"))
        for (language in content["languages"] as List<*>) {
            for (part in listOf("tokenizer", "rules")) {
                val entry = ((language as Map<*, *>)[part] as Map<*, *>)["brotli"] as Map<*, *>
                copy(entry, source, File(target, "$languagesPath/${entry["file"]}"))
            }
        }
    }

    private fun copy(entry: Map<*, *>, source: File, destination: File) {
        val file = File(source, entry["file"] as String)
        if (!file.exists()) throw GradleException("$file is missing: see tools/spelling/README.md")
        val bytes = file.readBytes()
        val sum = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte: Byte -> "%02x".format(byte) }
        if (sum != entry["sha256"]) throw GradleException("$file doesn't have the SHA-256 sum in tools/spelling/manifest.json")
        destination.parentFile.mkdirs()
        destination.writeBytes(bytes)
    }
}

fun registerSpelling(name: String, configuration: CollectSpelling.() -> Unit): TaskProvider<CollectSpelling> =
    tasks.register<CollectSpelling>(name) {
        manifest.set(spellingManifest)
        directory.set(spellingDirectory.path)
        files.from(fileTree(spellingDirectory) { exclude("**/*.bin", "engine/web/**") })
        required.set(spellingRequired)
        output.set(layout.buildDirectory.dir("spelling/$name"))
        configuration()
    }

val collectDesktopSpelling = registerSpelling("collectDesktopSpelling") {
    engines.put("linux-x86_64", "linux-x64/spelling/libhiki_spelling.so")
    languages.set("linux-x64/spelling")
}
val collectAndroidSpellingAssets = registerSpelling("collectAndroidSpellingAssets") { languages.set("spelling") }
val collectAndroidSpellingLibraries = registerSpelling("collectAndroidSpellingLibraries") {
    for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) engines.put("android-$abi", "$abi/libhiki_spelling.so")
}
// Xcode's build phase copies the languages into the app (docs/ios.md).
val collectIosSpellingData = registerSpelling("collectIosSpellingData") { languages.set("spelling") }
val collectIosSpellingLibraries = registerSpelling("collectIosSpellingLibraries") {
    engines.put("ios-arm64", "iosArm64/libnlprule_ffi.a")
    engines.put("ios-simulator-arm64", "iosSimulatorArm64/libnlprule_ffi.a")
}
val withIosSpelling = spellingDirectory.exists() || spellingRequired.get()

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(collectAndroidSpellingAssets, CollectSpelling::output)
        variant.sources.jniLibs?.addGeneratedSourceDirectory(collectAndroidSpellingLibraries, CollectSpelling::output)
    }
}

kotlin {
    jvmToolchain(21)

    jvm()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("hiki")
        browser {
            commonWebpackConfig {
                outputFileName = "hiki.js"
                // Port 8080 is taken on the development machine (Steam).
                devServer = (devServer ?: KotlinWebpackConfig.DevServer()).copy(open = false, port = 18731)
            }
        }
        binaries.executable()
    }

    android {
        namespace = "io.hiki.app.shared"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        androidResources {
            enable = true
        }
    }

    // The iOS app (docs/ios.md): one static framework, which the Xcode project in iosApp/ builds and embeds.
    listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "HikiShared"
            isStatic = true
            binaryOption("bundleId", "de.gipflig.hiki.shared")
            // docs/ios.md "Optimization": which of the compiler's optimization steps to skip, set by the workflow.
            providers.gradleProperty("hiki.iosCompilerArguments").orNull?.let { freeCompilerArgs += it.split(" ") }
        }
        if (withIosSpelling) {
            val libraries = layout.buildDirectory.dir("spelling/collectIosSpellingLibraries/${iosTarget.name}").get().asFile
            val nlprule = iosTarget.compilations.getByName("main").cinterops.create("nlprule") {
                val nativeDirectory = rootProject.layout.projectDirectory.dir("tools/spelling/native")
                definitionFile.set(nativeDirectory.file("nlprule.def"))
                includeDirs(nativeDirectory)
                extraOpts("-libraryPath", libraries.path, "-staticLibrary", "libnlprule_ffi.a")
            }
            tasks.named(nlprule.interopProcessingTaskName) {
                dependsOn(collectIosSpellingLibraries)
                inputs.files(collectIosSpellingLibraries)
            }
        }
    }

    compilerOptions {
        optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
    }

    sourceSets {
        // The cross-workspace move seam and its HTTP client, Compose-free so the server's jvmTest compiles them too
        // (its MoveClientEndToEndTest drives the real client against a hosted test server).
        commonMain {
            kotlin.srcDir("src/moveClient/kotlin")
        }
        commonMain.dependencies {
            api(project(":storage"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.latex.renderer)
            // Not latex-fonts-katex: Hiki ships the KaTeX fonts itself, with fixed italics (tools/fonts/build-katex-fonts.py).
        }
        // The spelling engine's library, for desktop and Android.
        jvmMain {
            kotlin.srcDir("src/jniSpelling/kotlin")
        }
        androidMain {
            kotlin.srcDir("src/jniSpelling/kotlin")
        }
        jvmMain.dependencies {
            // No `compose.desktop.currentOs` (deprecated in CMP 1.13): compose-ui's desktop artifact now contains
            // the native binaries for all desktop OSes; packaging strips the ones for other OSes.
            implementation(libs.kotlinx.coroutines.swing)
            // WOFF2 fonts inside SVGs (images/SvgTextOutlines.kt).
            implementation(libs.brotli.dec)
            // The in-process sync server (EmbeddedHikiServer, docs/operations.md §7: local mode).
            implementation(project(":server"))
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        wasmJsMain.dependencies {
            // The spelling engine's worker and its page side (docs/spellcheck.md "Web"), bundled by webpack.
            implementation(npm("hiki-spelling-worker", layout.projectDirectory.dir("web-spelling").asFile))
        }
        // Enter and Backspace from UIKit's text input: the iOS app's, and compiled into the desktop tests to test it.
        iosMain {
            kotlin.srcDir("src/iosTextInput/kotlin")
            kotlin.srcDir(if (withIosSpelling) "src/iosSpelling/kotlin" else "src/iosSpellingMissing/kotlin")
        }
        jvmTest {
            kotlin.srcDir("src/iosTextInput/kotlin")
        }
        jvmTest.dependencies {
            implementation(libs.compose.ui.test)
            // MultiEditorFuzzTest opens the server's SyncService on its SQLite driver.
            implementation(libs.sqldelight.runtime)
            // The broken originals, for MathItalicScreenshotTest's before/after.
            implementation(libs.latex.fonts.katex)
        }
    }
}

compose.resources {
    packageOfResClass = "io.hiki.app.resources"
}

compose.desktop {
    application {
        mainClass = "io.hiki.app.MainKt"
        // `./gradlew :app:createDistributable` (app/scripts/install-desktop.sh installs it as a desktop program).
        nativeDistributions {
            packageName = "Hiki"
            // Compose (jpackage) takes MAJOR.MINOR.PATCH, numeric: YY.MM.batch of the release version (docs/deploy.md,
            // "Version scheme"; e.g. 26.11.1 for 26.11.1.0). Fits every format: MSI wants MAJOR and MINOR <= 255 and
            // BUILD <= 65535, DMG a MAJOR > 0, DEB any. A fix-only patch keeps the package version of its batch.
            packageVersion = (rootProject.extra["hikiVersion"] as String).split('.').let { parts ->
                check(parts.size == 4 && parts.all { part -> part.toIntOrNull() != null }) { "Version ${parts.joinToString(".")} isn't YY.MM.batch.patch" }
                parts.take(3).joinToString(".")
            }
            description = "Hiki: pages, databases and sync for your workspaces"
            vendor = "Hiki"
            // The JVM modules the app and its embedded server need (jpackage's jlink image is minimal otherwise).
            includeAllModules = true
            // Next to the app as files, not in a jar: the engine reads them itself (SpellEngine.jvm.kt).
            appResourcesRootDir.set(collectDesktopSpelling.flatMap { it.output })
            linux {
                iconFile.set(project.file("icons/hiki.png"))
                shortcut = true
            }
        }
    }
}

// Native Wayland (README.md, Build and run): the distributable runs on a JetBrains Runtime with the Wayland toolkit
// when one is at hand: -Phiki.jbrHome or HIKI_JBR_HOME, else the newest one bundled with a JetBrains Toolbox IDE
// (nothing is downloaded). Those runtimes have no jlink/jpackage, so jpackage builds with the normal JDK and the JBR then replaces
// lib/runtime. Without one the app stays on the JDK's runtime (X11 through XWayland).
fun javaVersionOf(runtime: File): List<Int> =
    File(runtime, "release").takeIf { it.exists() }?.readLines()
        ?.firstOrNull { it.startsWith("JAVA_VERSION=") }
        ?.substringAfter('=')?.trim('"')?.split('.', '+', '_')?.mapNotNull { it.toIntOrNull() }
        .orEmpty()

val javaVersionOrder = Comparator<List<Int>> { left, right ->
    left.zip(right).map { (leftPart, rightPart) -> leftPart.compareTo(rightPart) }.firstOrNull { it != 0 }
        ?: left.size.compareTo(right.size)
}

val configuredJbrHome = providers.gradleProperty("hiki.jbrHome").orElse(providers.environmentVariable("HIKI_JBR_HOME"))
val waylandRuntime: File? = configuredJbrHome.orNull?.let(::File)
    ?: File(System.getProperty("user.home"), ".local/share/JetBrains/Toolbox/apps").listFiles().orEmpty()
        .map { ide -> File(ide, "jbr") }
        .filter { runtime -> File(runtime, "lib/libawt_wlawt.so").exists() }
        .maxWithOrNull(compareBy(javaVersionOrder) { runtime -> javaVersionOf(runtime) })

tasks.matching { it.name == "createDistributable" }.configureEach {
    val runtime = waylandRuntime ?: return@configureEach
    check(File(runtime, "lib/libawt_wlawt.so").exists()) { "hiki.jbrHome $runtime has no Wayland toolkit (lib/libawt_wlawt.so)" }
    inputs.property("waylandRuntime", runtime.absolutePath)
    val runtimeDir = layout.buildDirectory.dir("compose/binaries/main/app/Hiki/lib/runtime").get().asFile
    doLast {
        runtimeDir.deleteRecursively()
        // cp -a keeps the executable bits and symlinks (File.copyRecursively would not).
        val exitCode = ProcessBuilder("cp", "-a", runtime.absolutePath, runtimeDir.absolutePath).inheritIO().start().waitFor()
        check(exitCode == 0) { "Copying the Wayland runtime $runtime failed" }
        logger.lifecycle("Hiki: runtime replaced by $runtime (native Wayland available)")
    }
}

// `./gradlew :app:run`: the desktop app's embedded sync server serves the web build from this checkout at `/`
// (build it with `:app:wasmJsBrowserDistribution`; `webDirectory` in sync.properties overrides it). Only for
// development runs: a packaged app gets no such path.
tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    systemProperty("hiki.webDirectory", layout.buildDirectory.dir("dist/wasmJs/productionExecutable").get().asFile.absolutePath)
}

// DesktopSpellEngineTest checks texts with the real engine and data, and is skipped without them.
tasks.withType<Test>().configureEach {
    if (name == "jvmTest") {
        dependsOn(collectDesktopSpelling)
        systemProperty("hiki.spelling.testDirectory", layout.buildDirectory.dir("spelling/collectDesktopSpelling/linux-x64/spelling").get().asFile.path)
    }
}

// UI and screenshot tests hold Skia surfaces and images in native memory (outside -Xmx): a fresh test JVM per test
// class keeps one class's native memory from adding up with the next's.
// Those JVMs run side by side (half the cores, at most 4), since each class has its own JVM and its own output files.
fun Test.configureAppTestJvm() {
    forkEvery = 1
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    // Date format "System" follows the locale: one fixed locale (en-GB: "21 Nov 2026", 24-hour) whatever the machine's.
    systemProperty("user.language", "en")
    systemProperty("user.country", "GB")
}

// The *ScreenshotTest classes only render PNGs for review (build/*-screenshots) and take most of the suite's time, so
// jvmTest leaves them out; jvmScreenshotTest runs them (at the end of a UI feature), or -PwithScreenshots keeps them in.
val screenshotTests = "*ScreenshotTest"
val appJvmTest = tasks.named<Test>("jvmTest") {
    configureAppTestJvm()
    if (!providers.gradleProperty("withScreenshots").isPresent) {
        filter { excludeTestsMatching(screenshotTests) }
    }
}
// Multi-editor fuzz (docs/rtc.md §8, MultiEditorFuzzTest): 100 seeds in the normal jvmTest run;
// `-Phiki.editorFuzz.seeds=N`, `-Phiki.editorFuzz.firstSeed=S` and `-Phiki.editorFuzz.live=true` (R3) override it.
// `:app:editorFuzz` runs 2,000 seeds on its own.
val editorFuzzSeeds = providers.gradleProperty("hiki.editorFuzz.seeds")
val editorFuzzFirstSeed = providers.gradleProperty("hiki.editorFuzz.firstSeed")
val editorFuzzLive = providers.gradleProperty("hiki.editorFuzz.live")
appJvmTest.configure {
    editorFuzzSeeds.orNull?.let { systemProperty("hiki.editorFuzz.seeds", it) }
    editorFuzzFirstSeed.orNull?.let { systemProperty("hiki.editorFuzz.firstSeed", it) }
    editorFuzzLive.orNull?.let { systemProperty("hiki.editorFuzz.live", it) }
}
tasks.register<Test>("editorFuzz") {
    group = "verification"
    description = "Runs MultiEditorFuzzTest with 2,000 seeds (or -Phiki.editorFuzz.seeds)."
    testClassesDirs = appJvmTest.get().testClassesDirs
    classpath = appJvmTest.get().classpath
    configureAppTestJvm()
    filter { includeTestsMatching("io.hiki.app.editor.MultiEditorFuzzTest") }
    systemProperty("hiki.editorFuzz.seeds", editorFuzzSeeds.getOrElse("2000"))
    editorFuzzFirstSeed.orNull?.let { systemProperty("hiki.editorFuzz.firstSeed", it) }
    editorFuzzLive.orNull?.let { systemProperty("hiki.editorFuzz.live", it) }
}
// Pre-deploy runs split across cores, as the server's simulations: `-Phiki.editorFuzz.batches=K` registers
// editorFuzz1..K, each with its share of the 2,000 seeds (or `hiki.editorFuzz.seeds`) as a seed range of its own;
// `editorFuzzBatches` runs them in parallel (one Gradle run, `--max-workers` >= K). Read each batch's
// "Multi-editor fuzz: N seeds from S" line for the totals.
val editorFuzzBatches = providers.gradleProperty("hiki.editorFuzz.batches").orNull?.toInt()
if (editorFuzzBatches != null) {
    require(editorFuzzBatches in 1..64) { "hiki.editorFuzz.batches must be 1..64" }
    val totalSeeds = editorFuzzSeeds.getOrElse("2000").toInt()
    val firstSeed = editorFuzzFirstSeed.getOrElse("1").toInt()
    val batchTasks = (1..editorFuzzBatches).mapNotNull { batch ->
        val batchStart = firstSeed + totalSeeds * (batch - 1) / editorFuzzBatches
        val batchEnd = firstSeed + totalSeeds * batch / editorFuzzBatches
        if (batchEnd <= batchStart) return@mapNotNull null
        tasks.register<Test>("editorFuzz$batch") {
            group = "verification"
            description = "Runs seeds $batchStart until $batchEnd of MultiEditorFuzzTest."
            testClassesDirs = appJvmTest.get().testClassesDirs
            classpath = appJvmTest.get().classpath
            configureAppTestJvm()
            filter { includeTestsMatching("io.hiki.app.editor.MultiEditorFuzzTest") }
            systemProperty("hiki.editorFuzz.seeds", (batchEnd - batchStart).toString())
            systemProperty("hiki.editorFuzz.firstSeed", batchStart.toString())
            editorFuzzLive.orNull?.let { systemProperty("hiki.editorFuzz.live", it) }
            testLogging { showStandardStreams = true }
            outputs.upToDateWhen { false }
        }
    }
    tasks.register("editorFuzzBatches") {
        group = "verification"
        description = "Runs all $editorFuzzBatches batches of MultiEditorFuzzTest."
        dependsOn(batchTasks)
    }
}
tasks.register<Test>("jvmScreenshotTest") {
    group = "verification"
    description = "Renders the review screenshots (the *ScreenshotTest classes jvmTest leaves out)."
    testClassesDirs = appJvmTest.get().testClassesDirs
    classpath = appJvmTest.get().classpath
    configureAppTestJvm()
    filter { includeTestsMatching(screenshotTests) }
}

// ---------------------------------------------------------------------------------------------------
// Wasm production packaging.
//
// Problem (found in Protiki): Kotlin's development and production sync tasks both write into the same
// shared directory, `<root>/build/wasm/packages/hiki/kotlin/`, and webpack bundles whatever is there.
// When a development build ran in parallel (the `--continuous` dev server rebuilding after an edit), the
// production webpack picked up the ~22 MB development `.wasm` instead of Binaryen's optimised output.
//
// Fix: production webpack reads from its own directory, filled from exactly the same sources as the
// production sync task (optimised `.wasm` + glue, resources, Skiko runtime), so no other build can
// change its input. Webpack uses the input's parent as its project directory (where it writes
// webpack.config.js), so production also gets its own config file. The directory sits next to the
// shared one so webpack's upward node_modules search still finds `<root>/build/wasm/node_modules`.
// Afterwards `wasmJsVerifyDistribution` fails the build if the shipped app `.wasm` is not
// byte-identical to Binaryen's output.
// ---------------------------------------------------------------------------------------------------
val productionWebpackInput = rootProject.layout.buildDirectory.dir("wasm/packages/hiki-production/kotlin")

val isolateProductionWebpackInput = tasks.register<Sync>("wasmJsIsolateProductionWebpackInput") {
    description = "Copies the production Wasm executable into a directory only the production webpack reads."
    // Same sources and same producer tasks as the shared sync (Binaryen, resources, and the Skiko runtime,
    // which the Compose plugin wires in through `dependsOn`); the shared sync task itself is not needed.
    val productionSync = tasks.named<IncrementalSyncTask>("wasmJsProductionExecutableCompileSync").get()
    from(productionSync.from)
    dependsOn(productionSync.dependsOn)
    into(productionWebpackInput)
}

tasks.named<KotlinWebpack>("wasmJsBrowserProductionWebpack") {
    dependsOn(isolateProductionWebpackInput)
    inputFilesDirectory.set(productionWebpackInput)
}

// ---------------------------------------------------------------------------------------------------
// The SQLite worker's freshness.
//
// Problem (2026-11-17): the worker (storage/web-worker) reaches webpack as the npm package `hiki-sqlite-worker`, a
// `file:` dependency, which yarn installs as a **copy** in `<root>/build/wasm/node_modules` once and never refreshes:
// its version stays 0.0.0, and the npm install task doesn't track the directory's contents. The web app shipped the
// copy from before M8.4b, without the worker's `hikiFileNames` command; the app's start failed on it, uncaught, and
// the page stayed blank.
//
// Fix: every webpack run (production, development, the dev server) first refreshes the installed copy from the
// source, and has the source as an input (so a change to it alone rebuilds the bundle). `wasmJsVerifyDistribution`
// checks that the shipped worker has every command of the source's.
//
// The spelling worker (app/web-spelling, `hiki-spelling-worker`) is the same kind of package.
// ---------------------------------------------------------------------------------------------------
val workerPackages = mapOf(
    "hiki-sqlite-worker" to rootProject.layout.projectDirectory.dir("storage/web-worker"),
    "hiki-spelling-worker" to layout.projectDirectory.dir("web-spelling"),
)
val installedPackages = rootProject.layout.buildDirectory.dir("wasm/node_modules")

tasks.withType<KotlinWebpack>().configureEach {
    for ((packageName, source) in workerPackages) {
        inputs.dir(source).withPropertyName("$packageName source").withPathSensitivity(PathSensitivity.RELATIVE)
        val sourceDirectory = source.asFile
        val installedDirectory = installedPackages.get().dir(packageName).asFile
        doFirst {
            installedDirectory.mkdirs()
            for (file in sourceDirectory.listFiles().orEmpty().filter { it.isFile }) {
                file.copyTo(installedDirectory.resolve(file.name), overwrite = true)
            }
        }
    }
}

/**
 * Fails if the distribution does not contain Binaryen's optimised `.wasm` byte for byte, or if the `<style>` Compose
 * writes into its shadow root no longer has the hash the server's CSP allows ([composeStyleHash], from
 * `WebAppPolicy.COMPOSE_STYLE_HASH`): a Compose update that changes that text would otherwise leave the web app
 * unstyled behind the CSP.
 */
abstract class VerifyWasmDistribution : DefaultTask() {
    @get:InputFile
    abstract val optimizedWasm: RegularFileProperty

    @get:InputDirectory
    abstract val distribution: DirectoryProperty

    @get:Input
    abstract val composeStyleHash: Property<String>

    /** The SQLite worker's source (storage/web-worker/worker.js): the shipped worker must have all its commands. */
    @get:InputFile
    abstract val sqliteWorkerSource: RegularFileProperty

    /** The root project's directory: no shipped `.wasm` may contain it (see `compileProductionExecutableKotlinWasmJsOptimize`). */
    @get:Input
    abstract val buildRoot: Property<String>

    @TaskAction
    fun verify() {
        val expectedDigest = sha256(optimizedWasm.get().asFile)
        val shippedWasmFiles = distribution.get().asFile.walkTopDown().filter { it.extension == "wasm" }.toList()
        check(shippedWasmFiles.any { sha256(it) == expectedDigest }) {
            "The Wasm distribution does not contain the Binaryen-optimised app module " +
                "(${optimizedWasm.get().asFile}). Shipped: " +
                shippedWasmFiles.joinToString { "${it.name} (${it.length()} bytes)" }
        }
        val styleHashes = composeStyleHashesIn(optimizedWasm.get().asFile.readBytes())
        check(composeStyleHash.get() in styleHashes) {
            "The server's CSP allows Compose's shadow-root <style> by '${composeStyleHash.get()}', but this build's " +
                "style has ${styleHashes.ifEmpty { listOf("no :host rule found") }}. Update WebAppPolicy.COMPOSE_STYLE_HASH " +
                "(server) after checking the new text in a browser."
        }
        val workerCommands = workerCommandsIn(sqliteWorkerSource.get().asFile.readText())
        check(workerCommands.isNotEmpty()) { "No commands found in the worker's `const handlers = { ... }` (${sqliteWorkerSource.get().asFile})" }
        // The worker's chunk: SQLite's loader plus the worker's own error text.
        val workerChunks = distribution.get().asFile.walkTopDown().filter { it.extension == "js" }.map { it.readText() }
            .filter { script -> "sqlite3InitModule" in script && "unknown command" in script }.toList()
        val missing = workerCommands.filter { command ->
            workerChunks.none { chunk -> Regex("""[{,]\s*$command\s*:""").containsMatchIn(chunk) }
        }
        check(missing.isEmpty()) {
            "The distribution's SQLite worker lacks the commands $missing of storage/web-worker/worker.js: webpack " +
                "bundled a stale copy of it (build/wasm/node_modules/hiki-sqlite-worker)."
        }
        val rootBytes = buildRoot.get().toByteArray(Charsets.UTF_8)
        val absoluteSourcePath = Regex("""File '<[^>]+>/""")
        val withPaths = shippedWasmFiles.filter { module ->
            val bytes = module.readBytes()
            indexOf(bytes, rootBytes, 0) >= 0 || absoluteSourcePath.containsMatchIn(String(bytes, Charsets.ISO_8859_1))
        }
        check(withPaths.isEmpty()) { "Shipped .wasm files contain the build machine's path ${buildRoot.get()}: ${withPaths.map { it.name }}" }
        val summary = shippedWasmFiles.joinToString { "${it.name}: ${it.length() / 1024} KiB" }
        logger.lifecycle(
            "Wasm distribution verified (optimised app module present, Compose style hash matches the CSP, the SQLite " +
                "worker has its ${workerCommands.size} commands). $summary",
        )
    }

    /**
     * CSP hashes (`sha256-…`) of every candidate text of Compose's style in the module: from a `:host {` (with up to 8
     * bytes of leading whitespace) to each `}` within 4 KiB. The string literal is stored as Latin-1 bytes.
     */
    private fun composeStyleHashesIn(module: ByteArray): List<String> {
        val marker = ":host {".toByteArray(Charsets.ISO_8859_1)
        val hashes = mutableListOf<String>()
        var from = 0
        while (true) {
            val markerAt = indexOf(module, marker, from).takeIf { it >= 0 } ?: break
            from = markerAt + 1
            var start = markerAt
            val starts = mutableListOf(markerAt)
            while (start > 0 && markerAt - start < 8 && module[start - 1].toInt().toChar().isWhitespace()) starts += --start
            for (end in markerAt until minOf(module.size, markerAt + 4096)) {
                if (module[end] != '}'.code.toByte()) continue
                for (begin in starts) {
                    val digest = MessageDigest.getInstance("SHA-256").digest(module.copyOfRange(begin, end + 1))
                    hashes += "sha256-" + Base64.getEncoder().encodeToString(digest)
                }
            }
        }
        return hashes
    }

    /** The keys of the worker's `const handlers = { open: openRequest, ... }`. */
    private fun workerCommandsIn(source: String): List<String> {
        val body = Regex("""const handlers = \{([^}]*)}""").find(source)?.groupValues?.get(1) ?: return emptyList()
        return Regex("""(\w+)\s*:""").findAll(body).map { it.groupValues[1] }.toList()
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..haystack.size - needle.size) {
            for (offset in needle.indices) if (haystack[i + offset] != needle[offset]) continue@outer
            return i
        }
        return -1
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { byte: Byte ->
            "%02x".format(byte)
        }
}

// ---------------------------------------------------------------------------------------------------
// No build machine paths in the shipped app module (production only).
//
// Problem (2026-12-11, docs/web-load-perf.md §7.4): Kotlin/Wasm names a property reference of a file-private
// delegated property (`private val x by lazy`, `by mutableStateOf`) by its IR signature, which holds the source
// file's absolute path (`[ File '<hiki:app>/home/<user>/…/hiki/app/src/…/X.kt' <- …]`). The production module
// carried 68 such strings: the developer's home directory and checkout layout, shipped to every visitor.
//
// Fix: after Binaryen, the module's string constants (imported by name, so each import's name is its text) lose
// everything before the Gradle module's directory: `<hiki:app>app/src/…` (also a path from another checkout, which a
// klib from the shared build cache brings along). Only the import section changes; the strings only serve
// diagnostics (a property's identity text). Development builds keep the full paths (debugging is unchanged); the
// production `.wasm.map` isn't shipped, and its offsets after the import section no longer match (rebuild without
// this step to debug a production module). `wasmJsVerifyDistribution` fails if any shipped `.wasm` still holds the path.
// ---------------------------------------------------------------------------------------------------
tasks.named("compileProductionExecutableKotlinWasmJsOptimize") {
    doLast {
        outputs.files.asFileTree.matching { include("**/*.wasm") }.forEach { module ->
            module.writeBytes(WasmBuildPaths.stripFromImportNames(module.readBytes()))
        }
    }
}

/**
 * Makes the source paths in a wasm module's import names relative (see the comment above): `File '<module>/any/path/`
 * up to the Gradle module's `<name>/src/` loses the directories before it. Any machine's path goes, also one that came
 * with a klib from the shared build cache (built in another checkout).
 */
object WasmBuildPaths {
    /** An absolute source path in a signature: `File '<hiki:core>/home/…/hiki/core/src/…` → `File '<hiki:core>core/src/…`. */
    val absoluteSourcePath = Regex("""(File '<[^>]+>)/[^']*?/([A-Za-z0-9_.-]+/src/)""")

    private val marker = "File '<".toByteArray(Charsets.UTF_8)

    fun stripFromImportNames(wasm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(wasm, 0, 8)
        var position = 8
        while (position < wasm.size) {
            val sectionId = wasm[position].toInt() and 0xff
            val (size, start) = readLeb(wasm, position + 1)
            val end = start + size.toInt()
            if (sectionId != 2) {
                out.write(wasm, position, end - position)
                position = end
                continue
            }
            val section = ByteArrayOutputStream()
            val (count, afterCount) = readLeb(wasm, start)
            section.write(leb(count))
            var cursor = afterCount
            repeat(count.toInt()) {
                repeat(2) {
                    val (length, nameStart) = readLeb(wasm, cursor)
                    val nameEnd = nameStart + length.toInt()
                    val name = wasm.copyOfRange(nameStart, nameEnd)
                    val cleaned = if (contains(name, marker)) {
                        absoluteSourcePath.replace(String(name, Charsets.UTF_8), "$1$2").toByteArray(Charsets.UTF_8)
                    } else {
                        name
                    }
                    section.write(leb(cleaned.size.toLong()))
                    section.write(cleaned)
                    cursor = nameEnd
                }
                val descriptorStart = cursor
                val kind = wasm[cursor].toInt() and 0xff
                cursor++
                when (kind) {
                    0 -> cursor = skipLeb(wasm, cursor)
                    1 -> cursor = skipLimits(wasm, skipValueType(wasm, cursor))
                    2 -> cursor = skipLimits(wasm, cursor)
                    3 -> cursor = skipValueType(wasm, cursor) + 1
                    4 -> cursor = skipLeb(wasm, cursor + 1)
                    else -> error("Unknown import kind $kind in the wasm module")
                }
                section.write(wasm, descriptorStart, cursor - descriptorStart)
            }
            check(cursor == end) { "The wasm import section didn't parse to its end ($cursor of $end)" }
            val bytes = section.toByteArray()
            out.write(sectionId)
            out.write(leb(bytes.size.toLong()))
            out.write(bytes)
            position = end
        }
        return out.toByteArray()
    }

    fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        outer@ for (i in 0..haystack.size - needle.size) {
            for (offset in needle.indices) if (haystack[i + offset] != needle[offset]) continue@outer
            return true
        }
        return false
    }

    private fun readLeb(bytes: ByteArray, position: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var cursor = position
        while (true) {
            val byte = bytes[cursor].toInt() and 0xff
            cursor++
            result = result or ((byte and 0x7f).toLong() shl shift)
            shift += 7
            if (byte < 0x80) return result to cursor
        }
    }

    private fun skipLeb(bytes: ByteArray, position: Int): Int {
        var cursor = position
        while ((bytes[cursor].toInt() and 0x80) != 0) cursor++
        return cursor + 1
    }

    /** A value or reference type: one byte, or `ref`/`ref null` (0x64/0x63) followed by a heap type (signed LEB). */
    private fun skipValueType(bytes: ByteArray, position: Int): Int {
        val type = bytes[position].toInt() and 0xff
        return if (type == 0x63 || type == 0x64) skipLeb(bytes, position + 1) else position + 1
    }

    private fun skipLimits(bytes: ByteArray, position: Int): Int {
        val (flags, afterFlags) = readLeb(bytes, position)
        val afterMinimum = skipLeb(bytes, afterFlags)
        return if (flags and 1L != 0L) skipLeb(bytes, afterMinimum) else afterMinimum
    }

    private fun leb(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var rest = value
        do {
            var byte = (rest and 0x7f).toInt()
            rest = rest ushr 7
            if (rest != 0L) byte = byte or 0x80
            out.write(byte)
        } while (rest != 0L)
        return out.toByteArray()
    }
}

val verifyWasmDistribution = tasks.register<VerifyWasmDistribution>("wasmJsVerifyDistribution") {
    description = "Checks that the Wasm distribution ships the Binaryen-optimised module."
    dependsOn("compileProductionExecutableKotlinWasmJsOptimize")
    optimizedWasm.set(layout.buildDirectory.file("compileSync/wasmJs/main/productionExecutable/optimized/hiki.wasm"))
    distribution.set(layout.buildDirectory.dir("dist/wasmJs/productionExecutable"))
    composeStyleHash.set(
        providers.fileContents(rootProject.layout.projectDirectory.file("server/src/commonMain/kotlin/io/hiki/server/WebAppRoutes.kt"))
            .asText.map { source ->
                Regex("""COMPOSE_STYLE_HASH: String = "(sha256-[A-Za-z0-9+/=]+)"""").find(source)?.groupValues?.get(1)
                    ?: error("WebAppPolicy.COMPOSE_STYLE_HASH not found in the server's WebAppRoutes.kt")
            },
    )
    sqliteWorkerSource.set(rootProject.layout.projectDirectory.file("storage/web-worker/worker.js"))
    buildRoot.set(rootProject.layout.projectDirectory.asFile.absolutePath.trimEnd('/') + "/")
    dependsOn("wasmJsBrowserDistribution")
}

// Subresource Integrity (deploy.md D3): the page's own stylesheet and scripts get `integrity="sha384-…"` of the files
// shipped next to it, so a page and a bundle from different builds (a half-finished update) refuse to run together
// instead of mixing. webpack's chunks (SQLite) are loaded by its runtime without SRI; they stay under the CSP's 'self'.
tasks.named("wasmJsBrowserDistribution") {
    val distributionDirectory = layout.buildDirectory.dir("dist/wasmJs/productionExecutable")
    doLast {
        val directory = distributionDirectory.get().asFile
        val index = directory.resolve("index.html")
        var html = index.readText()
        for ((attribute, name) in listOf("href" to "hiki.css", "src" to "browser-check.js", "src" to "startup-diagnostics.js", "src" to "trusted-types.js", "src" to "hiki-loader.js", "src" to "hiki.js")) {
            val reference = "$attribute=\"$name\""
            check(html.split(reference).size == 2) { "index.html must reference $name exactly once as $reference" }
            val digest = MessageDigest.getInstance("SHA-384").digest(directory.resolve(name).readBytes())
            html = html.replace(reference, "$reference integrity=\"sha384-${Base64.getEncoder().encodeToString(digest)}\"")
        }
        index.writeText(html)
    }
    finalizedBy(verifyWasmDistribution)
}
