# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# JNI looks up these bridge classes and constructors by their JVM names.
-keep class de.manhhao.hoshi.** { *; }

# Offline-translation llama.cpp JNI bridge: R8 must not rename the class or its native methods,
# or the Java_moe_antimony_hoshi_features_ai_offline_LlamaBridge_* symbols in
# libhoshi_llama_jni.so won't resolve at runtime.
-keep class moe.antimony.hoshi.features.ai.offline.LlamaBridge { *; }

# Keep JavaScript interfaces exposed to WebView content.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# UniFFI's generated Kotlin/JNA bindings are part of the native ABI boundary.
-keep class uniffi.hoshiepub.** { *; }

# JNA's own native dispatcher looks up internal classes and fields such as
# com.sun.jna.Pointer.peer by their original JVM names.
-keep class com.sun.jna.** { *; }

# JNA also ships desktop AWT integration classes that are unused on Android.
-dontwarn java.awt.**

# Kuromoji resolves its packaged dictionary resources relative to Builder.class.
# Renaming/repackaging this class changes getResourceAsStream's lookup directory.
-keep class com.atilika.kuromoji.ipadic.Tokenizer$Builder { *; }

# libvlcjni resolves classes, factory methods, and callbacks by JVM name at load time.
# The Android AAR has no consumer rules. Keep its small Java bridge intact under R8.
-keep class org.videolan.libvlc.** { *; }
