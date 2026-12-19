import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // PowerInsight (z PenguinOS) - ekran w Jetpack Compose
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release always needs an external keystore. Test builds supply their own disposable one.
val releaseStore = providers.environmentVariable("FRANKEN_KEYSTORE").orNull?.takeIf { it.isNotBlank() }?.let { File(it) }
val releaseAlias = providers.environmentVariable("FRANKEN_KEY_ALIAS").orNull
val storeSecret = providers.environmentVariable("FRANKEN_STORE_PASSWORD").orNull
val keySecret = providers.environmentVariable("FRANKEN_KEY_PASSWORD").orNull
val canSignRelease = releaseStore?.let { store ->
    store.isAbsolute && store.isFile && !store.canonicalFile.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath())
} == true &&
    listOf(releaseAlias, storeSecret, keySecret).none { it.isNullOrBlank() }

android {
    namespace = "pl.luki.frankenflasher"
    compileSdk = 35

    defaultConfig {
        applicationId = "pl.luki.frankenflasher"
        minSdk = 26
        targetSdk = 35
        versionCode = 174
        versionName = "2.9.55"
    }
    signingConfigs {
        if (canSignRelease) create("externalRelease") {
            storeFile = releaseStore
            storeType = "pkcs12"
            storePassword = storeSecret
            keyAlias = releaseAlias
            keyPassword = keySecret
        }
    }
    buildTypes {
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = false
            if (canSignRelease) signingConfig = signingConfigs.getByName("externalRelease")
        }
    }
    lint { checkReleaseBuilds = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { jniLibs { useLegacyPackaging = true }; resources { excludes += setOf("META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES") } }
}

dependencies {
    implementation("org.tukaani:xz:1.10")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("com.github.luben:zstd-jni:1.5.6-3@aar")
    // PowerInsight: Compose + Material 3 (ikony wlasne w PiIcons - bez material-icons-extended)
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
}

// Nazwa pliku APK z numerem wersji, np. FrankenFlasher-0.4.5-debug.apk
base { archivesName.set("FrankenFlasher-" + android.defaultConfig.versionName) }

/**
 * Nakladka frameworka (RRO) dla miksu Franken z systemem AOSP: aapt2 + zipalign + apksigner z SDK, podpis tego samego wariantu co APK.
 * Gotowy plik trafia do assets aplikacji (franken_overlay.apk) - Franken dopisuje go do product/overlay.
 */
abstract class FrankenOverlayTask : DefaultTask() {
    @get:InputDirectory abstract val sources: DirectoryProperty
    @get:org.gradle.api.tasks.Optional @get:InputFile abstract val keystore: RegularFileProperty
    @get:Input abstract val releaseVariant: Property<Boolean>
    @get:Input abstract val aliasName: Property<String>
    @get:InputFile abstract val androidJar: RegularFileProperty
    @get:Input abstract val buildTools: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        check(keystore.isPresent) { "Release requires an external PKCS12 keystore and FRANKEN_* signing variables. See README." }
        val bt = File(buildTools.get())
        val src = sources.get().asFile
        val tmp = temporaryDir.apply { deleteRecursively(); mkdirs() }
        fun run(vararg cmd: Any) {
            val p = ProcessBuilder(cmd.map { it.toString() }).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "${cmd.first()} failed\n$out" }
        }
        val res = File(tmp, "res.zip")
        val unsigned = File(tmp, "unsigned.apk")
        val aligned = File(tmp, "aligned.apk")
        run(File(bt, "aapt2"), "compile", "--dir", File(src, "res"), "-o", res)
        run(File(bt, "aapt2"), "link", "-o", unsigned, "-I", androidJar.get().asFile,
            "--manifest", File(src, "AndroidManifest.xml"), "--min-sdk-version", "29", "--target-sdk-version", "35", res)
        run(File(bt, "zipalign"), "-f", "-p", "4", unsigned, aligned)
        val dst = outputDir.get().file("franken_overlay.apk").asFile
        dst.parentFile.mkdirs()
        val release = releaseVariant.get()
        run(File(bt, "apksigner"), "sign", "--ks", keystore.get().asFile,
            "--ks-pass", if (release) "env:FRANKEN_STORE_PASSWORD" else "pass:android",
            "--ks-key-alias", aliasName.get(),
            "--key-pass", if (release) "env:FRANKEN_KEY_PASSWORD" else "pass:android",
            "--out", dst, aligned)
    }
}

androidComponents {
    onVariants { variant ->
        val jar = sdkComponents.bootClasspath.map { jars -> jars.first { it.asFile.name == "android.jar" } }
        val version = android.buildToolsVersion
        val toolsPath = sdkComponents.sdkDirectory.map { sdk ->
            val dir = sdk.asFile.resolve("build-tools")
            (dir.resolve(version).takeIf { it.resolve("aapt2").isFile }
                ?: dir.listFiles()?.filter { it.resolve("aapt2").isFile }?.maxByOrNull { it.name })?.path
                ?: error("brak build-tools z aapt2 w $dir")
        }
        val release = variant.buildType == "release"
        val signing = android.signingConfigs.findByName(if (release) "externalRelease" else "debug")
        val overlay = tasks.register<FrankenOverlayTask>("frankenOverlay" + variant.name.replaceFirstChar { it.uppercase() }) {
            if (!release) dependsOn("validateSigningDebug")
            sources.set(layout.projectDirectory.dir("src/frankenOverlay"))
            releaseVariant.set(release)
            signing?.storeFile?.let { keystore.set(it) }
            aliasName.set(signing?.keyAlias ?: "")
            androidJar.set(jar)
            buildTools.set(toolsPath)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(overlay, FrankenOverlayTask::outputDir)
    }
}
