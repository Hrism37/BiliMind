import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bilimind.data.rag"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDirs("src/main/kotlin")
    // 与 :core:database / :data:llm 保持一致：Kotlin 源码放在 src/test/kotlin，
    // 必须显式加进 test 的 srcDirs，否则 Gradle 只认 src/test/java 会静默漏编译。
    sourceSets["test"].java.srcDirs("src/test/kotlin")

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

    // 纯 JVM 单测（Tokenizer / Bm25Index 都是不碰 Android API 的纯函数类）。
    // 刻意不引入 robolectric / mockk：libs.versions.toml 里没有这两个坐标，
    // 而 toml 由 lead 维护，本任务不允许改。因此 Bm25RagRetriever 本身不做单测
    // （它依赖 TranscriptRepository 接口，需要 fake，但 fake 用纯 Kotlin 也能写，
    // 只是 AppDispatchers 需要协程测试支持；见测试文件的说明）。
    testImplementation(libs.junit)
}
