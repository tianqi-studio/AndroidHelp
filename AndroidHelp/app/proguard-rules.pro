# ===== AndroidHelp 混淆规则 =====

# 保留行号信息，方便定位崩溃堆栈
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ----- 协议模型（kotlinx.serialization）-----
# 序列化器通过反射/生成的 serializer 查找，整包保留最稳妥
-keep class com.androidhelp.protocol.** { *; }
-keepclassmembers class com.androidhelp.protocol.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.androidhelp.protocol.**$$serializer { *; }
-keepclasseswithmembers class com.androidhelp.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ----- Shizuku -----
# Shizuku 通过 Binder + 反射访问自身类，且 Provider 由系统实例化，必须完整保留
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class androidx.annotation.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# ----- OkHttp -----
# OkHttp 5 自带 consumer rules，这里只做兜底
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ----- Kotlin / 协程 -----
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }