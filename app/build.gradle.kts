plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "pl.luki.frankenflasher"
    compileSdk = 35

    defaultConfig {
        applicationId = "pl.luki.frankenflasher"
        minSdk = 26
        targetSdk = 35
        versionCode = 112
        versionName = "2.8.2"
    }
    // Staly klucz podpisu - dzieki temu nowe wersje instaluja sie jako aktualizacja
    signingConfigs {
        create("franken") {
            storeFile = file("franken.p12")
            storeType = "pkcs12"
            storePassword = "frankenflasher"
            keyAlias = "franken"
            keyPassword = "frankenflasher"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("franken") }
        // Release (nie debuggable): ART kompiluje kod w pelni - dekompresja XZ w Javie wielokrotnie szybsza niz w debug.
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("franken") }
    }
    lint { checkReleaseBuilds = false; abortOnError = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true }; resources { excludes += setOf("META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES") } }
}

dependencies {
    implementation("org.tukaani:xz:1.10")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("com.github.luben:zstd-jni:1.5.6-3@aar")
}

// Nazwa pliku APK z numerem wersji, np. FrankenFlasher-0.4.5-debug.apk
base { archivesName.set("FrankenFlasher-" + android.defaultConfig.versionName) }

/**
 * Nakladka frameworka (RRO) dla miksu Franken z systemem AOSP: aapt2 + zipalign + apksigner z SDK, klucz franken.p12.
 * Gotowy plik trafia do assets aplikacji (franken_overlay.apk) - Franken dopisuje go do product/overlay.
 */
abstract class FrankenOverlayTask : DefaultTask() {
    @get:InputDirectory abstract val sources: DirectoryProperty
    @get:InputFile abstract val keystore: RegularFileProperty
    @get:InputFile abstract val androidJar: RegularFileProperty
    @get:Input abstract val buildTools: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val bt = java.io.File(buildTools.get())
        val src = sources.get().asFile
        val tmp = temporaryDir.apply { deleteRecursively(); mkdirs() }
        fun run(vararg cmd: Any) {
            val p = ProcessBuilder(cmd.map { it.toString() }).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { cmd.joinToString(" ") + "\n" + out }
        }
        val res = java.io.File(tmp, "res.zip")
        val unsigned = java.io.File(tmp, "unsigned.apk")
        val aligned = java.io.File(tmp, "aligned.apk")
        run(java.io.File(bt, "aapt2"), "compile", "--dir", java.io.File(src, "res"), "-o", res)
        run(java.io.File(bt, "aapt2"), "link", "-o", unsigned, "-I", androidJar.get().asFile,
            "--manifest", java.io.File(src, "AndroidManifest.xml"), "--min-sdk-version", "29", "--target-sdk-version", "35", res)
        run(java.io.File(bt, "zipalign"), "-f", "-p", "4", unsigned, aligned)
        val dst = outputDir.get().file("franken_overlay.apk").asFile
        dst.parentFile.mkdirs()
        run(java.io.File(bt, "apksigner"), "sign", "--ks", keystore.get().asFile, "--ks-type", "pkcs12",
            "--ks-pass", "pass:frankenflasher", "--ks-key-alias", "franken", "--key-pass", "pass:frankenflasher",
            "--out", dst, aligned)
    }
}

val frankenOverlay = tasks.register<FrankenOverlayTask>("frankenOverlay") {
    sources.set(layout.projectDirectory.dir("src/frankenOverlay"))
    keystore.set(layout.projectDirectory.file("franken.p12"))
    androidJar.set(androidComponents.sdkComponents.bootClasspath.map { l -> l.first { it.asFile.name == "android.jar" } })
    val btVersion = android.buildToolsVersion
    buildTools.set(androidComponents.sdkComponents.sdkDirectory.map { sdk ->
        val dir = sdk.asFile.resolve("build-tools")
        (dir.resolve(btVersion).takeIf { it.resolve("aapt2").isFile }
            ?: dir.listFiles()?.filter { it.resolve("aapt2").isFile }?.maxByOrNull { it.name })?.path
            ?: error("brak build-tools z aapt2 w $dir")
    })
}

androidComponents {
    onVariants { v -> v.sources.assets?.addGeneratedSourceDirectory(frankenOverlay, FrankenOverlayTask::outputDir) }
}
