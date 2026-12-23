import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.android)
}


configurations.all {
    resolutionStrategy {
        force("androidx.core:core:1.12.0")
        force("androidx.core:core-ktx:1.12.0")
        force("org.jetbrains.kotlin:kotlin-stdlib:1.9.0")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.0")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.0")
        force("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
        force("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
        force("androidx.room:room-common:2.6.1")
        force("com.squareup.okio:okio:3.6.0")
    }
}
android {
    namespace = "ru.queuejw.lumetro"
    compileSdk = 34
    buildToolsVersion = "34.0.0"
    ndkVersion = "27.0.12077973"

    buildFeatures {
        viewBinding = true
        buildConfig = true
        aidl = true
    }

    defaultConfig {
        applicationId = "ru.queuejw.lumetro"
        minSdk = 24
        targetSdk = 34
        versionCode = 262
        versionName = "7.24-pinpoint-global-tab"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }

    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_FILE")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storeType = "PKCS12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 方案 B：CI 提供固定 keystore（KEYSTORE_FILE）时用固定签名，否则沿用默认 debug 签名
            if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isShrinkResources = true
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/ocrModelAssets"))
        }
    }

    androidResources {
        noCompress += "xz"
    }

    packaging {
        // proot/loader 作为可执行文件放进 jniLibs，必须解压到 nativeLibraryDir
        // 才能 exec（Android 10+ 禁止 exec app 私有目录里 app 自己写入的 ELF，
        // nativeLibraryDir 是系统安装的、被豁免）。useLegacyPackaging=true 等价
        // 于 extractNativeLibs=true，确保 .so 落到文件系统而非直接从 APK 映射。
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols.add("**/libproot.so")
        jniLibs.keepDebugSymbols.add("**/libcxloader.so")
        jniLibs.keepDebugSymbols.add("**/libc++_shared.so")
    }
}

val compressOcrModels by tasks.registering(Exec::class) {
    val sourceDir = layout.projectDirectory.dir("src/main/modelAssets/models")
    val outputDir = layout.buildDirectory.dir("generated/ocrModelAssets/models")
    val archiveFile = outputDir.map { it.file("ocr_models.tar.xz") }
    val versionFile = outputDir.map { it.file("ocr_models.version") }

    inputs.dir(sourceDir)
    inputs.file(rootProject.layout.projectDirectory.file("tools/compress_ocr_models.py"))
    outputs.file(archiveFile)
    outputs.file(versionFile)

    val defaultPythonExecutable = providers.systemProperty("os.name").map { name ->
        if (name.startsWith("Windows", ignoreCase = true)) "python" else "python3"
    }

    commandLine(
        providers.gradleProperty("pythonExecutable").orElse(defaultPythonExecutable).get(),
        rootProject.layout.projectDirectory.file("tools/compress_ocr_models.py").asFile.absolutePath,
        "--source",
        sourceDir.asFile.absolutePath,
        "--output",
        archiveFile.get().asFile.absolutePath,
        "--version-output",
        versionFile.get().asFile.absolutePath,
    )
}

tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
        it.name.contains("lint", ignoreCase = true)
}.configureEach {
    dependsOn(compressOcrModels)
}

dependencies {
    implementation("com.belerweb:pinyin4j:2.5.1")
    implementation("org.tukaani:xz:1.12")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Pinpoint 全局检索：SQLite FTS5 + WAL（纯原生侧，不触碰 codexd.py / 前端红线）
    implementation("androidx.sqlite:sqlite-bundled:2.6.2")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.core:core:1.12.0")
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.collection)

    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.coroutines.core.jvm)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.recyclerview)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    implementation(libs.androidx.activity)
    implementation(libs.androidx.fragment)
    implementation(libs.material)

    implementation(libs.androidx.constraintlayout)

    implementation(libs.skydoves.colorpickerview)
    implementation(libs.coil)

}

// KSP/Kotlin 编译目标与 compileOptions(Java 17) 对齐；本机 JDK 为 20，
// 缺失此块时 kspReleaseKotlin 默认取 JDK 版本(20)触发 JVM-target 不一致。
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}
