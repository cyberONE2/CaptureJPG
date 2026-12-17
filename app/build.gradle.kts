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
        // 2.3.0 起不再有 Shizuku / Xposed 组件需要钉进主 dex，
        // 这两个 keep 配置文件已删除（早期版本遗留）。
        minSdk = 26
        targetSdk = 34
        versionCode = 51
        versionName = "2.3.2"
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

    lint {
        // release 构建不做 lintVital（它会跑完整 lint 分析，ARM 手机上要十几分钟）
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildTypes {
        release {
            // 只做 dex 分配与压缩，不混淆、不裁剪：
            // proguard-rules.pro 里是 -dontobfuscate / -dontshrink / -dontoptimize，
            // 避免把 Compose 运行时（大量反射 + 编译器生成代码）裁坏。
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 没有 keystore 时用 debug 签名，保证 release 也能直接出包
            // （之前只写了注释没实现，导致 assembleRelease 直接失败）
            val rel = signingConfigs.getByName("release")
            signingConfig = if (rel.storeFile != null) rel else signingConfigs.getByName("debug")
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
        // 本应用已不使用 AIDL（Shizuku 相关实现已移除）。
    }
    // 2.3.0 起不再包含 native 代码：LSPosed 的 SSL hook 已移除，
    // VPN 模式完全用 Kotlin 实现（tun2socks + SSLEngine 解密）。
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/*.kotlin_module")
    }
}

dependencies {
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
