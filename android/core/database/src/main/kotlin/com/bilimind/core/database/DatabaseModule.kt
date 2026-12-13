package com.bilimind.core.database

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import com.bilimind.core.common.log.AppLogger

/**
 * 数据库的唯一装配入口。
 *
 * 为什么做成 `object` + `create()`：与 `:core:security` 的 `SecurityModule` 保持同一种风格，
 * `:app` 的组合根里只需要一行 `DatabaseModule.create(context)`，不必知道 Room 的存在。
 *
 * **禁止使用 `fallbackToDestructiveMigration()`**：它会静默删库重建，
 * 用户的转写、下载进度、对话历史会全部消失且没有任何提示。契约第 9.1 节明确禁止。
 */
object DatabaseModule {

    private const val TAG = "DatabaseModule"

    /**
     * 迁移列表。
     *
     * v1 是首个版本，没有可迁移的起点，所以这里是空列表。
     * **从 v2 起，每提升 `@Database(version = ...)` 必须在这里补一条 `Migration(n, n+1)`**，
     * 并同时用 `MigrationTestHelper` 加单测；否则升级后打开数据库会直接抛
     * `IllegalStateException: A migration from n to n+1 was required but not found`。
     */
    private val MIGRATIONS: Array<Migration> = emptyArray()

    /**
     * 创建数据库实例。
     *
     * 不在这里做 `synchronized` 单例：单例职责属于组合根（`AppGraph`），
     * 本层每次都返回新实例，测试里可以随手建一个临时库，互不干扰。
     *
     * 外键约束不需要手动开：Room 在生成的 open helper 里会执行
     * `PRAGMA foreign_keys = ON`（只要 schema 里声明了外键），所以 CASCADE 是生效的。
     */
    fun create(context: Context): BiliMindDatabase {
        AppLogger.i(TAG, "打开数据库 ${BiliMindDatabase.NAME}")
        return Room
            .databaseBuilder(
                context.applicationContext,
                BiliMindDatabase::class.java,
                BiliMindDatabase.NAME,
            )
            .addMigrations(*MIGRATIONS)
            .build()
    }
}
