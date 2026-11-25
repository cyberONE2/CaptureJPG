# ============================================================
# 目标：让 R8 真正裁剪，把整个应用塞进一个 dex
#
# 为什么必须单 dex：
#   APK 有 classes.dex / classes2.dex 时，系统创建 ContentProvider
#   只保证 classes.dex 可用，随后立刻 call() ShizukuProvider。
#   若 rikka.shizuku.Shizuku 在 classes2.dex → NoClassDefFoundError
#   → binder 线程崩溃 → 进程死。表现就是「Shizuku 运行时才闪退」。
#
#   multiDexKeepProguard / multiDexKeepFile 在 AGP 8 + R8 下不生效
#   （实测两类仍在 classes2.dex），所以只能走"单 dex"这条路。
# ============================================================

# 不混淆（保留类名，Xposed/LSPosed 反射依赖）
-dontobfuscate

# 允许裁剪，但保守优化
-dontoptimize
-keepattributes *
-keepattributes Signature,InnerClasses,EnclosingMethod

# ---------------- 必须保留 ----------------

# 应用自身（含 Compose UI、反射、JNI 回调）
-keep class com.yg.capturejpg.** { *; }

# Shizuku / Sui：provider 会在辅助 dex 就绪前被调用，且大量反射
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class moe.shizuku.** { *; }

# Xposed / LSPosed（模块入口靠 xposed_init 反射加载）
-keep class de.robv.android.xposed.** { *; }
-keep class com.yg.capturejpg.lsp.** { *; }

# JNI 回调：native 层按名字调 onImage
-keepclasseswithmembernames class * {
    native <methods>;
}
-keepclassmembers class * {
    @androidx.annotation.Keep <methods>;
}

# Compose：编译器生成的调用点靠反射解析
-keep class androidx.compose.** { *; }
-keep class androidx.compose.runtime.** { *; }
-dontwarn androidx.compose.**

# Activity / Service / Provider 等组件
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.app.Application
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.content.BroadcastReceiver

# 序列化 / Parcelable
-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# ---------------- 警告抑制 ----------------
-dontwarn rikka.shizuku.**
-dontwarn rikka.sui.**
-dontwarn moe.shizuku.**
-dontwarn de.robv.android.xposed.**
-dontwarn androidx.**
-dontwarn kotlin.**
-dontwarn org.jetbrains.**
