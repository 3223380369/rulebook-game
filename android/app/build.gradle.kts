plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 签名信息不入库：从 android/keystore.properties 读取（见 keystore.properties.example）。
// 未配置时 debug 构建使用 Android 默认的 debug.keystore；正式发布请在本地或 CI Secrets 中配置自己的签名。
// 用标准库手写 key=value 解析，不依赖 java.util.Properties 的 import（Gradle Kotlin DSL 脚本
// 不会自动导入 java.util.*，直接写 java.util.Properties() 会报 Unresolved reference: util）。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps: Map<String, String> = if (keystorePropsFile.exists()) {
    keystorePropsFile.readLines().mapNotNull { line ->
        val s = line.trim()
        if (s.isEmpty() || s.startsWith("#") || s.startsWith("!") || "=" !in s) null
        else {
            val kv = s.split("=", limit = 2)
            kv[0].trim() to kv[1].trim()
        }
    }.toMap()
} else emptyMap()
val hasCustomKeystore = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    .all { keystoreProps[it]?.isNotBlank() == true }

android {
    namespace = "com.rulebook.game"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rulebook.game"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "2.0.0-native"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasCustomKeystore) {
            create("rulebook") {
                storeFile = file(keystoreProps.getValue("storeFile"))
                storePassword = keystoreProps.getValue("storePassword")
                keyAlias = keystoreProps.getValue("keyAlias")
                keyPassword = keystoreProps.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // 未配置自定义签名时回退 AGP 默认 debug 签名
            if (hasCustomKeystore) signingConfig = signingConfigs.getByName("rulebook")
        }
        release {
            isMinifyEnabled = false
            if (hasCustomKeystore) signingConfig = signingConfigs.getByName("rulebook")
        }
    }
    compileOptions {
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
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
