import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 本地签名：keystore.properties 放在仓库根目录，已在 .gitignore 里排除。
// 该文件缺失时回落到 -P 参数（CI 用），两者都没有则产出未签名 APK。
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun signingValue(keystoreKey: String, gradlePropertyName: String): String? =
    keystoreProperties.getProperty(keystoreKey)?.takeIf { it.isNotBlank() }
        ?: providers.gradleProperty(gradlePropertyName).orNull

// keystore.properties 里不写 storeFile 时，默认认领仓库根目录的这把密钥。
val LOCAL_KEYSTORE_NAME = "bilisponsorskip-release.jks"

val releaseVersionName = providers.gradleProperty("releaseVersionName").orNull
    ?: keystoreProperties.getProperty("versionName")?.takeIf { it.isNotBlank() }
val releaseVersionCode = (providers.gradleProperty("releaseVersionCode").orNull
    ?: keystoreProperties.getProperty("versionCode"))?.let { value ->
    value.toIntOrNull() ?: error("releaseVersionCode must be an integer, got: $value")
}
val releaseStoreFile = signingValue("storeFile", "releaseStoreFile")
    ?: LOCAL_KEYSTORE_NAME.takeIf { rootProject.file(it).exists() }
val releaseStorePassword = signingValue("storePassword", "releaseStorePassword")
val releaseKeyAlias = signingValue("keyAlias", "releaseKeyAlias")
val releaseKeyPassword = signingValue("keyPassword", "releaseKeyPassword")
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }

android {
    namespace = "io.github.kirinbunny.bilisponsorskip"
    compileSdk = 35

    sourceSets {
        getByName("main").res.srcDir("../assets/android-res")
    }

    defaultConfig {
        applicationId = "io.github.kirinbunny.bilisponsorskip"
        minSdk = 24
        targetSdk = 35
        versionCode = releaseVersionCode ?: 1003008
        versionName = releaseVersionName ?: "1.3.8-fork.1"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(requireNotNull(releaseStoreFile))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    packaging {
        // LSPosed loads module native libraries directly from base.apk. They
        // therefore need to stay uncompressed and page-aligned for the linker.
        jniLibs.useLegacyPackaging = false
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
        )
    }

    lint {
        checkReleaseBuilds = false
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("org.luckypray:dexkit:2.2.0")
    implementation("com.google.android.material:material:1.8.0")
    implementation("androidx.preference:preference:1.2.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
