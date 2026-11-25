import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.yg.capturejpg"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.yg.capturejpg"

        // 必须把这些类钉进主 dex，否则启动直接闪退。
        //
        // 原因：系统创建 ContentProvider / Application 时只保证 classes.dex 已加载。
        // ART 的 native multidex 会加载后续 dex，但 CLASSLOADER 对组件类的解析
        // 发生在更早的 AMS 阶段。实测把 App / EarlyInit / MainActivity 全放进
        // classes2.dex 后，进程在 Application.onCreate 之前就死了，
        // 连 /sdcard/Android/data/<pkg>/ 都没建出来。
        //
        // 这个配置之前存在，被我误删过一次，教训记在这里。
        // minSdk >= 21 时 AGP 不生成 main dex list，这两个配置无效但留着无害。
        // 组件类在 classes2.dex 是正常的，ART 会加载全部 dex。
        multiDexEnabled = true
        // 把 Shizuku 类钉进主 dex，否则 ShizukuProvider.call() 在辅助 dex 就绪前
        // 被系统调用时会 NoClassDefFoundError（只在 Shizuku 服务运行时才触发）。
        multiDexKeepProguard = file("multidex-keep.pro")
        multiDexKeepFile = file("multidex-keep.txt")
        minSdk = 26
        targetSdk = 34
        versionCode = 48
        versionName = "2.2.0"
    }

    signingConfigs {
        create("release") {
            // 签名信息从 keystore/keystore.properties 或环境变量读取，
            // 不把密码写进仓库。缺文件时回退到 debug 签名，保证能出包。
            val propFile = rootProject.file("keystore/keystore.properties")
            val props = Properties()
            if (propFile.exists()) propFile.inputStream().use { props.load(it) }

            val storePath = props.getProperty("storeFile")
                ?: System.getenv("CAPTUREJPG_STORE_FILE")
            if (storePath != null && rootProject.file(storePath).exists()) {
                storeFile = rootProject.file(storePath)
                storePassword = props.getProperty("storePassword")
                    ?: System.getenv("CAPTUREJPG_STORE_PASSWORD")
                keyAlias = props.getProperty("keyAlias") ?: "xkwgrab"
                keyPassword = props.getProperty("keyPassword")
                    ?: System.getenv("CAPTUREJPG_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // 必须开启 R8，才能让 multiDexKeepProguard 生效，
            // 从而把 Shizuku 的类钉在 classes.dex（见 multidex-keep.pro 里的原因说明）。
            // 但这里**不做混淆、不做裁剪**：保留全部类名、全部代码，
            // 避免把 Compose 运行时（大量反射 + 编译器生成代码）裁坏。
            // 必须开 R8：只有开启后 multiDexKeepProguard 才会被 D8 用于计算主 dex 内容。
            // proguard-rules.pro 里用了 -dontobfuscate / -dontshrink / -dontoptimize，
            // 所以这里只做 dex 分配，不改名、不删代码、不优化。
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            isMinifyEnabled = false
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
        // 不用 aidl 编译：AGP 自带的 aidl 是 x86_64，arm64 主机跑不起来。
        // IShizukuShell 的 Stub 已用系统 arm64 aidl 生成好，直接放在
        // app/src/main/java/moe/shizuku/server/IShizukuShell.java
    }
    // native 库用 build-native.sh 预编译到 src/main/jniLibs（宿主机 arm64 跑不了 NDK 自带 clang）
    sourceSets["main"].jniLibs.srcDirs("src/main/jniLibs")
    packaging {
        jniLibs.useLegacyPackaging = false
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/*.kotlin_module")
    }
}

dependencies {
    // Xposed API：只在编译期需要，运行时由 LSPosed 提供
    compileOnly(files("libs/api-82.jar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("androidx.lifecycle:lifecycle-service:2.8.2")

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.foundation:foundation-layout")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
