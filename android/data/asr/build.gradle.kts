import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bilimind.data.asr"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDirs("src/main/kotlin")
    // AGP 默认只认 src/test/java；本工程统一用 src/test/kotlin，
    // 不显式加这条，单测文件会被静默忽略（构建成功但一个测试都没跑）。
    sourceSets["test"].java.srcDirs("src/test/kotlin")

    // WAV 解析、时间戳映射、请求构造都是纯 JVM 逻辑；AppLogger 内部调用 android.util.Log，
    // 纯 JVM 单测里让它返回默认值（空操作），否则会抛 "Method d in android.util.Log not mocked"。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    buildFeatures {
        buildConfig = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:common"))
    implementation(project(":core:network"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    // 详见 docs/asr-feasibility.md：ASR 的 WAV/限流/时间戳映射都是纯函数，不需要 Robolectric 或真机。
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
