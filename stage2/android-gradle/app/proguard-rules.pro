# Keep ALL module classes (core planner, DSP, audio processor, hooks, JNI, records, proxies)
# untouched by R8 while still shrinking unused Compose / Material3 / COUI / AndroidX libraries.
-keep class dev.amautomix.diagnostics.** { *; }
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**
-dontwarn com.google.android.exoplayer2.**

# Keep all JNI native methods and their declaring classes
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep COUI reflection / runtime hooks safely
-dontwarn com.itos.coui.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
