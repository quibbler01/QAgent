plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.example.zhipuquota"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.zhipuquota"
        minSdk = 26
        targetSdk = 35
        versionCode = 201
        versionName = "2.0.1"
        // 16KB 页对齐（Android 15+ 设备均为 64 位）：仅保留 64 位 ABI。
        // ML Kit 预编译库的 32 位变体（armeabi-v7a/x86）只有 4KB 对齐版本，
        // 留着会在 16KB 兼容性检查里报「未对齐」且永不被 64 位设备加载
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            // 不开混淆/压缩（isMinifyEnabled 默认 false）；自用 release 包：
            // 用 debug keystore 签名，assembleRelease 产物即可直接安装
            signingConfig = signingConfigs.getByName("debug")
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
        buildConfig = true // AppLog 用 BuildConfig.DEBUG 区分 debug/release 日志级别
    }

    // 纯 JVM 单测里 AppLog/SystemClock 走 android.jar 桩：未开启时任何经过
    // ToolRegistry.execute 的测试都会抛 "Method ... not mocked"
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 16KB 页对齐要求：.so 必须未压缩（STORED）且在 zip 内 16KB 对齐存放。
        // debug 包默认 useLegacyPackaging=true（压缩存储）会触发系统「16KB 对齐」兼容性警告
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)

    // OCR 工具（mlkit 文字识别中文版，端侧离线模型 ~15MB）
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    // 语音输入：sherpa-onnx 端侧离线流式识别（本地 AAR，GitHub Release v1.12.23，
    // .so 已 16KB 页对齐，abiFilters 已裁到 arm64-v8a/x86_64；模型 ~27MB 在 assets）
    implementation(files("libs/sherpa-onnx-1.12.23.aar"))

    // 扫码（mlkit 条码识别，端侧模型 ~3MB，二维码/商品条码等全格式）+ CameraX 相机预览
    // CameraX 1.4.2+：libimage_processing_util_jni.so 修复了 16KB 页对齐（1.3.x 未对齐）
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")

    // Markdown 渲染（mikepenz multiplatform-markdown-renderer，Compose 原生）
    implementation(libs.markdown.renderer)
    implementation(libs.markdown.renderer.m3)

    // 离线环境：junit 走 settings 里本地 maven 仓库 app/libs-repo（网络恢复后可换回 libs.junit）
    testImplementation("junit:junit:4.13.2")
}

// 显式声明 JUnit4 框架（离线场景 Gradle 自动检测对本地仓库组件失效）
tasks.withType<Test>().configureEach {
    useJUnit()
}
