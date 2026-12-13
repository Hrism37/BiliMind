import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    // 解析 B站 JSON 响应用的 DTO 全是 @Serializable，没有这个插件会把它们当普通类，
    // 运行期才炸「Serializer has not been found」。必须在插件块里声明。
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.bilimind.data.parser"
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
    // `api` 而不是 `implementation`：BiliParser 接口签名里出现 VideoInfo / Transcript /
    // AppResult 这些 core:common 的类型，:app 直接从 data:parser 拿到它们时
    // 必须能解析，所以向消费者传递导出。这是契约里唯一合理的 api 依赖。
    api(project(":core:common"))
    // 反向：:core:network 只提供 OkHttpClient 工厂与错误映射的实现细节，
    // 上层不需要看见，用 implementation。
    implementation(project(":core:network"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    // :core:network 用 implementation 依赖 okhttp，不传递；本模块直接用到
    // OkHttpClient / Request / Headers，必须自己声明，否则编译期解析不到符号。
    implementation(libs.okhttp)

    testImplementation(libs.junit)
}
