import java.net.URI
// yt-dlp on Android: builds the `library` and `ffmpeg` parts of the youtubedl-kotlin submodule
// (third_party/youtubedl-kotlin, GPL-3.0) with this project's toolchain. Bundles Python, FFmpeg and QuickJS
// (yt-dlp's JavaScript runtime for YouTube challenges); arm64 only, Android 11+ at run time.
// The bundled yt-dlp is replaced with the latest nightly at build time; the app also updates it daily.
plugins {
    id("com.android.library")
}
val upstream = rootProject.file("third_party/youtubedl-kotlin")

android {
    namespace = "com.sipun.youtubedl_android"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26 }
    sourceSets["main"].apply {
        manifest.srcFile("$upstream/library/src/main/AndroidManifest.xml")
        kotlin.directories += listOf("$upstream/library/src/main/kotlin", "$upstream/ffmpeg/src/main/kotlin")
        jniLibs.srcDirs("$upstream/library/src/main/jniLibs", "$upstream/ffmpeg/src/main/jniLibs")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

// Latest yt-dlp nightly as res/raw/ytdlp; refreshed when older than a day. Offline: the submodule's bundled copy.
abstract class FetchYtdlpNightly : DefaultTask() {
    @get:Internal abstract val bundled: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun fetch() {
        val out = outputDir.file("raw/ytdlp").get().asFile
        out.parentFile.mkdirs()
        try {
            URI("https://github.com/yt-dlp/yt-dlp-nightly-builds/releases/latest/download/yt-dlp").toURL().openStream().use { i -> out.outputStream().use { i.copyTo(it) } }
            check(out.readBytes().take(2) == listOf('#'.code.toByte(), '!'.code.toByte())) { "not a yt-dlp zipapp" }
        } catch (e: Exception) {
            logger.warn("yt-dlp nightly download failed (${e.message}); using the bundled copy")
            bundled.get().asFile.copyTo(out, overwrite = true)
        }
    }
}
androidComponents {
    onVariants { variant ->
        val fetch = tasks.register<FetchYtdlpNightly>("fetchYtdlpNightly${variant.name.replaceFirstChar { it.uppercase() }}") {
            bundled.set(file("$upstream/library/src/main/res/raw/ytdlp"))
            outputs.upToDateWhen {
                val out = outputDir.file("raw/ytdlp").get().asFile
                out.isFile && System.currentTimeMillis() - out.lastModified() < 86_400_000L
            }
        }
        variant.sources.res?.addGeneratedSourceDirectory(fetch, FetchYtdlpNightly::outputDir)
    }
}

dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.+")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.+")
    implementation("commons-io:commons-io:2.+")
    implementation("org.apache.commons:commons-compress:+")
}
