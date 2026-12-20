import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.bilimind.feature.summary"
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
        compose = true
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
    api(project(":core:ui"))
    // 「继续对话」在总结页内展开聊天面板：复用 feature:chat 的 ChatPanel / ChatViewModel。
    // feature:chat 不反向依赖 summary，不会形成循环依赖。
    implementation(project(":feature:chat"))
    // 总结页导出转写稿 TXT/DOCX：SAF CreateDocument。
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    // 章节 JSON / 引用片段的解析只用到 JsonElement API（parseToJsonElement、
    // buildJsonObject），不声明 @Serializable，所以只需要运行时库，
    // 不必引入 kotlin-serialization 编译器插件。
    implementation(libs.kotlinx.serialization.json)

    // 只测纯函数（章节解析、引用解析、时间戳格式），都不碰 Android framework，
    // JUnit 直测即可，不需要 Robolectric。
    testImplementation(libs.junit)
}
