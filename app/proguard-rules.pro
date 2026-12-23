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
# PP-OCRv5 JNI looks these classes and native methods up by name.
-keep class me.fleey.ppocrv5.ocr.** { *; }

# Pinpoint (GPLv3) 全局检索引擎：AIDL + Shizuku UserService 反射入口 + SQLite JNI
-keep class com.pocketeverything.app.ipc.** { *; }
-keep class com.pocketeverything.app.fs.** { *; }
-keep class com.pocketeverything.app.search.** { *; }
-keep class com.pocketeverything.app.fs.ShizukuFsService { *; }
-keep class com.pocketeverything.app.PinpointBridge { *; }
-keep class com.pocketeverything.app.PinpointBridge$Row { *; }
-keep class com.pocketeverything.app.indexer.** { *; }
-keep class com.pocketeverything.app.parser.** { *; }
-keep class com.pocketeverything.app.data.** { *; }
-keep class com.pocketeverything.app.filter.** { *; }
-keep class androidx.sqlite.driver.bundled.** { *; }
-keepattributes InnerClasses,Signature
