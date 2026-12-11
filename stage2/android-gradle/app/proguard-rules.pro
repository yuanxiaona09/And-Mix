# Tree-shake unused UI / AndroidX / Compose / COUI classes ONLY.
# Disable bytecode optimization and obfuscation so Xposed/LSPosed hookers,
# lambdas, compileOnly host/xposed APIs, JNI bindings, and reflection remain
# 100% identical to unminified builds.
-dontoptimize
-dontobfuscate

-keep class dev.amautomix.diagnostics.** { *; }
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**
-dontwarn com.google.android.exoplayer2.**

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

-dontwarn com.itos.coui.**
-dontwarn kotlin.**
-dontwarn kotlinx.**