-keep class ua.starky.audiokniga.data.model.** { *; }
-keepclassmembers class kotlinx.serialization.json.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontwarn okhttp3.**
-dontwarn org.conscrypt.**

# NewPipeExtractor: Rhino и protobuf-lite дёргаются рефлексией.
-keep class org.schabi.newpipe.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn org.jsoup.**
-dontwarn javax.annotation.**
-dontwarn org.schabi.newpipe.**