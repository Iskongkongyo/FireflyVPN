import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
    id("stringfog")
}

val backendOrigin = providers.environmentVariable("FIREFLY_API_BASE_URL")
    .getOrElse("https://api.example.invalid").trim().trimEnd('/')
val backendUri = runCatching { URI(backendOrigin) }.getOrNull()
require(
    backendUri?.host != null && backendUri.rawUserInfo == null && backendUri.rawPath.isEmpty() &&
        backendUri.rawQuery == null && backendUri.rawFragment == null &&
        (backendUri.scheme == "https" || (backendUri.scheme == "http" && backendUri.host == "127.0.0.1"))
) { "FIREFLY_API_BASE_URL must be an HTTPS origin or a local http://127.0.0.1 origin." }

val releaseSigningProperties = rootProject.file("keystore.properties").takeIf { it.isFile }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}
val releaseSigningFields = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
require(releaseSigningProperties == null || releaseSigningFields.all {
    !releaseSigningProperties.getProperty(it).isNullOrBlank()
}) { "keystore.properties must provide storeFile, storePassword, keyAlias and keyPassword." }

val configuredReleaseCertificate = releaseSigningProperties?.let { properties ->
    val store = KeyStore.getInstance(
        rootProject.file(properties.getProperty("storeFile")),
        properties.getProperty("storePassword").toCharArray()
    )
    val certificate = requireNotNull(store.getCertificate(properties.getProperty("keyAlias"))) {
        "The configured signing key alias has no certificate."
    }
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))
}
val releaseCertificate = configuredReleaseCertificate
    ?: providers.environmentVariable("FIREFLY_RELEASE_CERT_SHA256").getOrElse("").trim().lowercase()
require(releaseCertificate.isEmpty() || releaseCertificate.matches(Regex("[0-9a-f]{64}"))) {
    "FIREFLY_RELEASE_CERT_SHA256 must contain 64 hexadecimal digits."
}

android {
    namespace = "org.example.fireflyvpn"
    compileSdk = 35

    defaultConfig {
        applicationId = providers.environmentVariable("FIREFLY_APPLICATION_ID").getOrElse("org.example.fireflyvpn")
        buildConfigField("String", "API_BASE_URL", "\"$backendOrigin\"")
        minSdk = 24
        targetSdk = 35
        versionCode = 27
        versionName = "3.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        externalNativeBuild {
            cmake {
                cppFlags("")
                // 仅编译需要输出的两种 ARM 架构
                abiFilters("armeabi-v7a", "arm64-v8a")
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }

    val releaseSigning = releaseSigningProperties?.let { properties ->
        signingConfigs.create("release") {
            storeFile = rootProject.file(properties.getProperty("storeFile"))
            storePassword = properties.getProperty("storePassword")
            keyAlias = properties.getProperty("keyAlias")
            keyPassword = properties.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = releaseSigning
            buildConfigField("String", "RELEASE_CERT_SHA256", "\"$releaseCertificate\"")
        }
        debug {
            isMinifyEnabled = false
            buildConfigField("String", "RELEASE_CERT_SHA256", "\"\"")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.all {
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED"
            )
        }
    }

    sourceSets {
        getByName("androidTest").assets.srcDir("../protocol/crypto-v2/test-vectors")
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.6"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 压缩 native libraries 以减小 APK 体积
        // 代价是首次启动时需要解压，略慢一点点
        jniLibs {
            useLegacyPackaging = true
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    ndkVersion = "25.1.8937393"
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("org.jsoup:jsoup:1.24.1")
    // Core Android
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    
    // Jetpack Compose - using stable BOM version
    implementation(platform("androidx.compose:compose-bom:2023.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    // Camera / QR scanning
    implementation("androidx.camera:camera-camera2:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")
    implementation("com.google.mlkit:barcode-scanning:17.2.0")
    implementation("com.google.zxing:core:3.5.3")
    
    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.6")
    
    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    
    // Network
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.google.code.gson:gson:2.10.1")
    
    // Room Database
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("net.zetetic:sqlcipher-android:4.13.0")
    
    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.0.0")
    
    // sing-box core (libbox)
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
    
    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2023.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // StringFog Runtime
    implementation("com.github.megatronking.stringfog:xor:5.0.0")
}

// StringFog 字符串混淆
configure<com.github.megatronking.stringfog.plugin.StringFogExtension> {
    implementation = "com.github.megatronking.stringfog.xor.StringFogImpl"
    enable = true
    fogPackages = arrayOf("org.example.fireflyvpn") // 只加密我们自己的代码
    kg = com.github.megatronking.stringfog.plugin.kg.RandomKeyGenerator()
    mode = com.github.megatronking.stringfog.plugin.StringFogMode.base64
}
