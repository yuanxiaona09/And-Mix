# Xposed / LSPosed module entry point and API
-keep class dev.amautomix.diagnostics.TransitionDiagnostics { *; }
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**
-dontwarn com.google.android.exoplayer2.**

# Android Manifest components
-keep class dev.amautomix.diagnostics.SettingsActivity { *; }
-keep class dev.amautomix.diagnostics.AutoMixApplication { *; }
-keep class dev.amautomix.diagnostics.SettingsProvider { *; }

# Keep all JNI native methods and their declaring classes
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class dev.amautomix.diagnostics.TahoeDuration { *; }
-keep class dev.amautomix.diagnostics.TahoeSmartPcm { *; }
-keep class dev.amautomix.diagnostics.TahoePcmStream { *; }
-keep class dev.amautomix.diagnostics.TahoeResampler { *; }
-keep class dev.amautomix.diagnostics.TahoeUacOutput { *; }

# Keep dynamic Proxy handlers and cross-process settings models
-keep class dev.amautomix.diagnostics.HostSettingsEntry$** { *; }
-keep class dev.amautomix.diagnostics.ModuleSettings { *; }
-keep class dev.amautomix.diagnostics.ModuleSettings$** { *; }
-keep class dev.amautomix.diagnostics.DacVolumeStore { *; }

# Keep COUI reflection / runtime hooks safely
-dontwarn com.itos.coui.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
