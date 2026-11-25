# 主 dex 规则（R8 的 --main-dex-rules 等价物）
# 强制这些类落在 classes.dex
-keep class com.yg.capturejpg.ShizukuBinderProvider { *; }
-keep class com.yg.capturejpg.EarlyInit { *; }
-keep class com.yg.capturejpg.App { *; }
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class moe.shizuku.** { *; }
