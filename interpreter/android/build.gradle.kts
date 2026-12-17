plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.1.0"
}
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
        versionCode = 5
        versionName = "0.5"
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
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies { testImplementation("junit:junit:4.13.2") }
