# ============================================================
# 只做 dex 分配与压缩：不混淆、不裁剪、不优化。
# 目标是避免 R8 把 Compose 运行时（大量反射 + 编译器生成代码）裁坏。
# （早期版本为把 Shizuku 类钉进主 dex 才开 R8，相关代码在 2.3.0 已移除。）
# ============================================================

-dontobfuscate

# 允许裁剪，但保守优化
-dontoptimize
-keepattributes *
-keepattributes Signature,InnerClasses,EnclosingMethod

# ---------------- 必须保留 ----------------

# 应用自身（含 Compose UI、反射、JNI 回调）
-keep class com.yg.capturejpg.** { *; }

# VPN 抓包栈：TunStack / Ip / UdpForwarder 之间有大量内部调用与反射式回调
-keep class com.yg.capturejpg.vpn.** { *; }
-keep class com.yg.capturejpg.mitm.** { *; }

# 保留带 native 方法的类名（备用，当前版本不含 native 代码）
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

-dontwarn androidx.**
-dontwarn kotlin.**
-dontwarn org.jetbrains.**
