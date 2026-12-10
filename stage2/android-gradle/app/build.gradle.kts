import org.gradle.api.tasks.compile.JavaCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val stageDir = rootDir.parentFile!!
val legacyAndroidDir = File(stageDir, "android")
val sharedBuildDir = File(stageDir, "build")
val depsDir = File(sharedBuildDir, "deps")

val moduleVersionCode = 496
val moduleVersionName = "0.6.0-beta12"

val generatedFixtureDir = layout.buildDirectory.dir("generated/fixture").get().asFile
val generatedLegacyJavaDir = layout.buildDirectory.dir("generated/legacy-java").get().asFile
val generatedExoClassesDir = layout.buildDirectory.dir("generated/exo-classes").get().asFile
val generatedExoJar = layout.buildDirectory.file("generated/exo-api.jar").get().asFile
val generatedJniDir = layout.buildDirectory.dir("generated/jniLibs").get().asFile

val syncLegacyJava = tasks.register<Sync>("syncLegacyJava") {
    from(File(legacyAndroidDir, "src")) {
        include("*.java")
        exclude("SettingsActivity.java")
    }
    into(File(generatedLegacyJavaDir, "dev/amautomix/diagnostics"))
}

val generateFixture = tasks.register("generateFallbackPlaybackFixture") {
    outputs.dir(generatedFixtureDir)
    doLast {
        val pkgDir = File(generatedFixtureDir, "dev/amautomix/diagnostics")
        pkgDir.mkdirs()
        File(pkgDir, "FallbackPlaybackFixture.java").writeText(
            """
            package dev.amautomix.diagnostics;

            final class FallbackPlaybackFixture {
                static final boolean ALL_STYLES = true;
                static final String MODULE_VERSION = "$moduleVersionName";
                static final boolean ENABLED = false;
                static final boolean STYLE_EIGHT_SEEK = true;
                static final boolean NATIVE_PITCH = false;
                static final boolean SHARED_OUTPUT = false;
                static final boolean SHARED_EARLY_RELEASE = false;
                static final boolean SMART_ENTRANCE = true;
                static final boolean SMART_REVERB = false;
                static final boolean SMART_PREDECODE = false;
                static final boolean SMART_PREPARED_SHARED = false;
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
    }
}

val compileExoApi = tasks.register<JavaCompile>("compileExoApiStubs") {
    source = fileTree(File(legacyAndroidDir, "exo-api")) { include("**/*.java") }
    classpath = files()
    destinationDirectory.set(generatedExoClassesDir)
    options.release.set(17)
    options.encoding = "UTF-8"
}

val jarExoApi = tasks.register<Jar>("jarExoApiStubs") {
    dependsOn(compileExoApi)
    from(generatedExoClassesDir)
    archiveFileName.set(generatedExoJar.name)
    destinationDirectory.set(generatedExoJar.parentFile)
}

val syncNativeLibs = tasks.register<Copy>("syncNativeLibs") {
    from(File(sharedBuildDir, "apple-schedule/libam_apple_schedule.so"))
    from(File(sharedBuildDir, "hq-resample/libam_hq_resample.so"))
    into(File(generatedJniDir, "arm64-v8a"))
}

android {
    namespace = "dev.amautomix.experimental"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "dev.amautomix.experimental"
        minSdk = 31
        targetSdk = 37
        versionCode = moduleVersionCode
        versionName = moduleVersionName
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    signingConfigs {
        create("localDebug") {
            storeFile = File(sharedBuildDir, "debug-signing.p12")
            storePassword = "android"
            keyAlias = "local-debug"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("localDebug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("localDebug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets {
        getByName("main") {
            java.directories.add(generatedLegacyJavaDir.absolutePath)
            java.directories.add(generatedFixtureDir.absolutePath)
            resources.directories.add(File(legacyAndroidDir, "resources").absolutePath)
            res.directories.add(File(legacyAndroidDir, "res").absolutePath)
            jniLibs.directories.add(generatedJniDir.absolutePath)
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
            )
        }
    }
}

tasks.configureEach {
    if (name.startsWith("compile") || name.startsWith("merge") || name.startsWith("process")) {
        if (name != "compileExoApiStubs") {
            dependsOn(generateFixture, syncLegacyJava, jarExoApi, syncNativeLibs)
        }
    }
}

dependencies {
    compileOnly(files(File(depsDir, "xposed.jar")))
    compileOnly(files(generatedExoJar))
    implementation(files(File(depsDir, "xposed-service.jar")))

    val couiVersion = "17.0.0"
    implementation("io.github.itoseo:coui:$couiVersion")
    implementation("io.github.itoseo:coui-material3:$couiVersion")
    implementation("io.github.itoseo:coui-icons:$couiVersion")

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation3:navigation3-ui:1.2.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.ui:ui:1.13.0")
    implementation("androidx.compose.animation:animation:1.13.0")
    implementation("androidx.compose.foundation:foundation:1.13.0")
    implementation("androidx.compose.runtime:runtime:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
}
