# BiliMind R8 规则
#
# 只保留"不加就会在 release 崩溃"的条目，不加宽泛的 -keep class com.bilimind.**
# ——过度保留会让 R8 的努力白费，包体也下不来。

# ---- Kotlinx Serialization ----
# 序列化器由编译器插件生成，R8 会当成无用代码删掉；缺了这段 release 会在
# 第一次解析上游 JSON 时抛 SerializationException，而 debug 完全正常。
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.bilimind.**$$serializer { *; }
-keepclassmembers class com.bilimind.** {
    *** Companion;
}
-keepclasseswithmembers class com.bilimind.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---- OkHttp / Okio ----
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---- Compose ----
-dontwarn androidx.compose.**

# ---- 崩溃定位 ----
# 保留行号，否则线上堆栈全是 "Unknown Source"，没法排查。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
