plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.multicamtracker"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.multicamtracker"
        minSdk = 33
        targetSdk = 35
        versionCode = 4
        versionName = "0.4.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            // 실기기 바로 설치가 가능하도록 디버그 키로 서명 (스토어 배포 시 별도 키스토어 교체)
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }
}

val rustWorkspaceDir = rootProject.file("rust")
val jniLibsOutDir = file("src/main/jniLibs")
val skipCargoBuild = providers.gradleProperty("skipCargoNdk").map { it.toBoolean() }.getOrElse(false)

fun registerCargoNdkTask(taskName: String, isRelease: Boolean) =
    tasks.register<Exec>(taskName) {
        group = "rust"
        description = "Build Rust tracker-jni shared library via cargo-ndk"
        workingDir = rustWorkspaceDir
        onlyIf { !skipCargoBuild }

        val args = mutableListOf(
            "cargo", "ndk",
            "--platform", "33",
            "-t", "arm64-v8a",
            "-o", jniLibsOutDir.absolutePath,
            "build", "-p", "tracker-jni"
        )
        if (isRelease) args += "--release"

        val ndkPath = System.getenv("ANDROID_NDK_HOME") ?: android.ndkDirectory.absolutePath
        environment("ANDROID_NDK_HOME", ndkPath)
        commandLine(args)
    }

val cargoNdkDebug = registerCargoNdkTask("cargoNdkBuildDebug", isRelease = false)
val cargoNdkRelease = registerCargoNdkTask("cargoNdkBuildRelease", isRelease = true)

tasks.configureEach {
    if (name == "mergeDebugJniLibFolders") {
        dependsOn(cargoNdkDebug)
    } else if (name == "mergeReleaseJniLibFolders") {
        dependsOn(cargoNdkRelease)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.onnxruntime.android)
}
