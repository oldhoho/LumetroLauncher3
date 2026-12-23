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
# v7.25: Quick Search (MIT) core algorithms + native bridge called from Java SlotPanels
-keep class com.tk.quicksearch.QuickSearchBridge { *; }
-keep class com.tk.quicksearch.QuickSearchBridge$Row { *; }
-keep class com.tk.quicksearch.QuickSearchSources { *; }
-keep class com.tk.quicksearch.search.** { *; }
-keep class com.tk.quicksearch.tools.calculator.CalculatorUtils { *; }
-keep class com.tk.quicksearch.tools.unitConverter.UnitConverterUtils { *; }
