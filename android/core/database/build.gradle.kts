import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.bilimind.core.database"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDirs("src/main/kotlin")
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

ksp {
    // `@Database(exportSchema = true)` 要求把生成的 schema JSON 落盘，否则 Room 会报
    // "Schema export directory is not provided to the annotation processor so we cannot export
    // the schema. You can either provide room.schemaLocation ... or set exportSchema to false."
    // 这些 JSON 是将来写 Migration 和跑 MigrationTestHelper 的唯一依据，必须进版本库。
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    api(project(":core:common"))
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)

    // PreferencesStore 的 DataStore 实现（docs/01 把「Repository 实现 · Room · DataStore」
    // 划在同一数据层）。DataStore 用 `implementation` 而非 `api`：上层只看见
    // core:common 的 PreferencesStore 接口，不该感知 DataStore 这个具体实现。
    implementation(libs.androidx.datastore.preferences)

    // 只测纯函数（TextCodec 编解码、Converters 枚举往返）。这些类不碰 Android framework，
    // 所以不需要 Robolectric —— 而 libs.versions.toml 里也没有 robolectric 坐标，
    // 按任务约束不能自行添加。Room 的 DAO/SQL 正确性只能靠 CI 里的编译 + 后续 instrumentation 测。
    testImplementation(libs.junit)
}
