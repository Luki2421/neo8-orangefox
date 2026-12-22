import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // PowerInsight (z PenguinOS) - ekran w Jetpack Compose
    id("org.jetbrains.kotlin.plugin.compose")
}

// Staly klucz podpisu w repo (swiadoma decyzja wlasciciela): nowe wersje instaluja sie jako aktualizacja, a aplikacja
// i nakladka w ROM-ie maja ten sam podpis. Inny klucz: zmienne FRANKEN_KEYSTORE, _KEY_ALIAS, _STORE_PASSWORD, _KEY_PASSWORD.
fun env(name: String) = providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }
val ownStore = env("FRANKEN_KEYSTORE")?.let { File(it) }
if (ownStore != null) check(ownStore.isAbsolute && ownStore.isFile) { "FRANKEN_KEYSTORE: potrzebna bezwzgledna sciezka do istniejacego pliku PKCS12" }
fun secret(name: String, builtIn: String) = if (ownStore == null) builtIn else checkNotNull(env(name)) { "FRANKEN_KEYSTORE jest ustawione, brakuje $name" }
val signStore = ownStore ?: file("franken.p12")
val signAlias = secret("FRANKEN_KEY_ALIAS", "franken")
val signStorePass = secret("FRANKEN_STORE_PASSWORD", "frankenflasher")
val signKeyPass = secret("FRANKEN_KEY_PASSWORD", "frankenflasher")

android {
    namespace = "pl.luki.frankenflasher"
    compileSdk = 35

    defaultConfig {
        applicationId = "pl.luki.frankenflasher"
        minSdk = 26
        targetSdk = 35
        versionCode = 175
        versionName = "2.9.56"
    }
    signingConfigs {
        create("franken") {
            storeFile = signStore
            storeType = "pkcs12"
            storePassword = signStorePass
            keyAlias = signAlias
            keyPassword = signKeyPass
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("franken") }
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("franken")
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
 * Nakladka frameworka (RRO) dla miksu Franken z systemem AOSP: aapt2 + zipalign + apksigner z SDK, ten sam podpis co APK.
 * Gotowy plik trafia do assets aplikacji (franken_overlay.apk) - Franken dopisuje go do product/overlay.
 */
abstract class FrankenOverlayTask : DefaultTask() {
    @get:InputDirectory abstract val sources: DirectoryProperty
    @get:InputFile abstract val keystore: RegularFileProperty
    @get:Input abstract val aliasName: Property<String>
    @get:Internal abstract val storeSecret: Property<String>
    @get:Internal abstract val keySecret: Property<String>
    @get:InputFile abstract val androidJar: RegularFileProperty
    @get:Input abstract val buildTools: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val bt = File(buildTools.get())
        val src = sources.get().asFile
        val tmp = temporaryDir.apply { deleteRecursively(); mkdirs() }
        fun run(vararg cmd: Any) {
            // hasla przez srodowisko procesu, nie w argumentach polecenia
            val p = ProcessBuilder(cmd.map { it.toString() }).redirectErrorStream(true)
                .apply { environment().putAll(mapOf("FF_STORE" to storeSecret.get(), "FF_KEY" to keySecret.get())) }.start()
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
        run(File(bt, "apksigner"), "sign", "--ks", keystore.get().asFile, "--ks-pass", "env:FF_STORE",
            "--ks-key-alias", aliasName.get(), "--key-pass", "env:FF_KEY", "--out", dst, aligned)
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
        val overlay = tasks.register<FrankenOverlayTask>("frankenOverlay" + variant.name.replaceFirstChar { it.uppercase() }) {
            sources.set(layout.projectDirectory.dir("src/frankenOverlay"))
            keystore.set(signStore)
            aliasName.set(signAlias)
            storeSecret.set(signStorePass)
            keySecret.set(signKeyPass)
            androidJar.set(jar)
            buildTools.set(toolsPath)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(overlay, FrankenOverlayTask::outputDir)
    }
}
