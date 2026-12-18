import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.bilimind.data.llm"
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

    // 引擎代码通过 AppLogger 调用 android.util.Log；纯 JVM 单测里这些方法没有真实实现，
    // 默认会抛 "Method d in android.util.Log not mocked"。让未实现的 android.* 方法返回默认值，
    // 日志调用变成无副作用空操作，测试才能覆盖到成功/失败路径。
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
    implementation(project(":core:security"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    // WorkBuddy 的 SSE / 信封 / 请求头解析都是纯 JVM 逻辑，用 JUnit 直测，
    // 不需要 Robolectric 或真机。
    testImplementation(libs.junit)
}
