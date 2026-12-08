# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.yyh.aiphone.**$$serializer { *; }
-keepclassmembers class com.yyh.aiphone.** {
    *** Companion;
}
-keepclasseswithmembers class com.yyh.aiphone.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Shizuku
-keep class rikka.shizuku.** { *; }
# Loaded by class name inside Shizuku's app_process, not through the manifest.
-keep class com.yyh.aiphone.shizuku.** { *; }
