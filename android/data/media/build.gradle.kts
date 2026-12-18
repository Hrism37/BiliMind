import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bilimind.data.media"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDirs("src/main/kotlin")
    // AGP 默认只认 src/test/java；本工程统一用 src/test/kotlin。
    sourceSets["test"].java.srcDirs("src/test/kotlin")

    // Mp4Demuxer 内部经 AppLogger 调用 android.util.Log；纯 JVM 单测里让它返回默认值，
    // 否则 demux 会抛 "Method d in android.util.Log not mocked"（与 data:asr / data:llm 一致）。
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
    implementation(project(":core:common"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
