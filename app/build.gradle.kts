import org.gradle.process.ExecOperations
import java.util.Properties
import javax.inject.Inject

plugins {
    id("com.android.application") version "9.3.1"
}

// local.properties (gitignored) holds your Worker URL and token, written by
// sync-worker/scripts/setup.sh, and your release signing key. Both get baked into your own
// builds, so never share an APK built here. CI has no local.properties and builds without them.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

fun quoted(key: String): String =
    "\"" + localProperties.getProperty(key, "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "io.github.vquand.anddiary"
    compileSdk = 36
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "io.github.vquand.anddiary"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk.abiFilters += "arm64-v8a"
        buildConfigField("String", "SYNC_URL", quoted("diary.sync.url"))
        buildConfigField("String", "SYNC_TOKEN", quoted("diary.sync.token"))
    }

    localProperties.getProperty("diary.release.storeFile")?.let { storeFilePath ->
        signingConfigs.create("release") {
            storeFile = file(storeFilePath)
            storePassword = localProperties.getProperty("diary.release.storePassword")
            keyAlias = localProperties.getProperty("diary.release.keyAlias")
            keyPassword = localProperties.getProperty("diary.release.storePassword")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes.getByName("debug") {
        applicationIdSuffix = ".debug"
    }

    buildTypes.getByName("release") {
        signingConfig = signingConfigs.findByName("release")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main").assets.directories.add(rootProject.file("assets").absolutePath)
}

dependencies {
    val ink = "1.1.0-alpha12"
    implementation("androidx.ink:ink-authoring:$ink")
    implementation("androidx.ink:ink-brush:$ink")
    implementation("androidx.ink:ink-geometry:$ink")
    implementation("androidx.ink:ink-rendering:$ink")
    implementation("androidx.ink:ink-storage:$ink")
    implementation("androidx.ink:ink-strokes:$ink")
    // Web companion sign-in: Google's QR scanner UI, no camera permission in this app.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

abstract class BuildRustLibrary @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val artwork: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cargoFiles: ConfigurableFileCollection

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:LocalState
    abstract val cargoTarget: DirectoryProperty

    @get:OutputDirectory
    abstract val jniLibraries: DirectoryProperty

    @TaskAction
    fun build() {
        val abi = "aarch64-linux-android"
        val toolchain = ndkDirectory.dir("toolchains/llvm/prebuilt/linux-x86_64/bin").get().asFile
        val clang = toolchain.resolve("${abi}26-clang")
        check(clang.canExecute()) { "Android NDK Linux x86-64 toolchain not found at $clang" }
        val target = cargoTarget.get().asFile

        exec.exec {
            workingDir(sources.get().asFile.parentFile)
            environment("CARGO_TARGET_DIR", target)
            environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", clang)
            environment("CC_aarch64_linux_android", clang)
            environment("AR_aarch64_linux_android", toolchain.resolve("llvm-ar"))
            environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
            commandLine("cargo", "build", "--locked", "--release", "--target", abi)
        }

        target.resolve("$abi/release/liband_diary.so").copyTo(
            jniLibraries.file("arm64-v8a/liband_diary.so").get().asFile,
            overwrite = true,
        )
    }
}

val buildRustLibrary = tasks.register<BuildRustLibrary>("buildRustLibrary") {
    sources.set(rootProject.layout.projectDirectory.dir("src"))
    artwork.set(rootProject.layout.projectDirectory.dir("assets"))
    cargoFiles.from(rootProject.file("Cargo.toml"), rootProject.file("Cargo.lock"))
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    ndkVersion.set(android.ndkVersion)
    cargoTarget.set(rootProject.layout.projectDirectory.dir("target"))
    jniLibraries.set(layout.buildDirectory.dir("generated/rustJniLibs"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRustLibrary, BuildRustLibrary::jniLibraries)
}
