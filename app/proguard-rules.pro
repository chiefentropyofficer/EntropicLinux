# Add project-specific ProGuard/R8 keep rules here.
# These are applied on top of the bundled defaults (proguard-android-optimize.txt) when the
# build type has minifyEnabled = true.
#
# Keep a class that is referenced only by reflection / from XML, e.g.:
# -keep class com.example.SomeClass { *; }
#
# Preserve line numbers for readable crash stack traces, then hide the original file name:
# -keepattributes SourceFile,LineNumberTable
# -renamesourcefileattribute SourceFile

# R14 (audit P-1): keep rules against the day minifyEnabled is turned on.
# The release buildType currently ships with minify disabled, but the JNI layer
# resolves Kotlin symbols by declaration — guard them now so enabling R8 can never
# strip the native bridge or the reflection-touched classes.
-keep class com.entropic.linux.runtime.EntropicHwcNative { *; }
-keep class com.entropic.linux.EntropicContracts { *; }
-keep class com.entropic.linux.provider.DistroContentProvider { *; }
-keep class com.entropic.linux.ui.CrashReportProvider { *; }
-keepattributes SourceFile,LineNumberTable
