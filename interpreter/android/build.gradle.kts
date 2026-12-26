import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.1.0"
}

// 本地音色包（sherpa-onnx OfflineTts）：构建时按固定版本和 SHA-256 下载 AAR，
// 只抽出 classes.jar 和 arm64-v8a / x86_64 的原生库；语音模型由用户在应用内按需下载，不打进 APK。
abstract class PrepareSherpaTask : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun prepare() {
        val out = outputDir.get().asFile.apply { mkdirs() }
        val aar = File(out, "sherpa-onnx.aar")
        if (!aar.isFile || sha256(aar) != sha256.get()) {
            logger.lifecycle("Downloading ${url.get()}")
            URI(url.get()).toURL().openStream().use { input ->
                aar.outputStream().use { input.copyTo(it) }
            }
            check(sha256(aar) == sha256.get()) { "sherpa-onnx AAR SHA-256 mismatch" }
        }
        val classes = File(out, "classes.jar")
        val jni = File(out, "jni").apply { deleteRecursively(); mkdirs() }
        ZipFile(aar).use { zip ->
            val classesEntry = zip.getEntry("classes.jar") ?: error("classes.jar missing from AAR")
            zip.getInputStream(classesEntry).use { input -> classes.outputStream().use { input.copyTo(it) } }
            for (abi in listOf("arm64-v8a", "x86_64")) {
                for (lib in listOf("libonnxruntime.so", "libsherpa-onnx-c-api.so", "libsherpa-onnx-cxx-api.so", "libsherpa-onnx-jni.so")) {
                    val entry = zip.getEntry("jni/$abi/$lib") ?: error("missing jni/$abi/$lib in AAR")
                    val dest = File(jni, "$abi/$lib").apply { parentFile.mkdirs() }
                    zip.getInputStream(entry).use { input -> dest.outputStream().use { input.copyTo(it) } }
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

val prepareSherpa = tasks.register<PrepareSherpaTask>("prepareSherpaOnnx") {
    url.set("https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-1.13.8.aar")
    sha256.set("633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96")
    outputDir.set(layout.buildDirectory.dir("generated/sherpa"))
}

tasks.named("preBuild") { dependsOn(prepareSherpa) }

// 固定签名：CI 通过环境变量注入 keystore（与主应用 release.yml 相同的 secrets）。
// 每次构建必须用同一把 key 签名，Android 才允许覆盖安装并保留应用数据（含 WebView 里的 B 站登录 Cookie）。
// 需要的环境变量：RELEASE_KEYSTORE_PATH / RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD
val keystorePath: String? = System.getenv("RELEASE_KEYSTORE_PATH")
val hasStableSigning = !keystorePath.isNullOrBlank() && file(keystorePath).exists()

android {
    namespace = "app.interpreter.bili"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.interpreter.bili"
        minSdk = 29
        targetSdk = 35
        versionCode = 80
        versionName = "0.26.10"
    }
    signingConfigs {
        if (hasStableSigning) {
            create("stable") {
                storeFile = file(keystorePath!!)
                storeType = "PKCS12"
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        named("debug") {
            if (hasStableSigning) signingConfig = signingConfigs.getByName("stable")
        }
        named("release") {
            if (hasStableSigning) signingConfig = signingConfigs.getByName("stable")
        }
    }
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(prepareSherpa.flatMap { it.outputDir.dir("jni") })
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(files(prepareSherpa.flatMap { it.outputDir.file("classes.jar") }).builtBy(prepareSherpa))
    implementation("org.apache.commons:commons-compress:1.27.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
