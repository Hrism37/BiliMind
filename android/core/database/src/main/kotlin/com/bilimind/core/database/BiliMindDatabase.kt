package com.bilimind.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.bilimind.core.database.converter.Converters
import com.bilimind.core.database.dao.AiProviderDao
import com.bilimind.core.database.dao.ChatDao
import com.bilimind.core.database.dao.DownloadDao
import com.bilimind.core.database.dao.ModelConfigDao
import com.bilimind.core.database.dao.SummaryDao
import com.bilimind.core.database.dao.TranscriptDao
import com.bilimind.core.database.dao.VideoDao
import com.bilimind.core.database.entity.AiProviderEntity
import com.bilimind.core.database.entity.ConversationEntity
import com.bilimind.core.database.entity.DownloadChunkEntity
import com.bilimind.core.database.entity.DownloadTaskEntity
import com.bilimind.core.database.entity.MessageEntity
import com.bilimind.core.database.entity.ModelConfigEntity
import com.bilimind.core.database.entity.SubtitleEntity
import com.bilimind.core.database.entity.SummaryEntity
import com.bilimind.core.database.entity.TranscriptEntity
import com.bilimind.core.database.entity.TranscriptSegmentEntity
import com.bilimind.core.database.entity.VideoEntity
import com.bilimind.core.database.entity.VideoPartEntity

/**
 * 全应用唯一的 Room 数据库。
 *
 * 为什么 `exportSchema = true`：契约要求 schema JSON 进版本库。没有 schema 快照，
 * 将来写 Migration 只能靠猜旧表结构，而猜错的代价是用户数据损坏。
 * 导出目录在 build.gradle.kts 的 `room.schemaLocation` 里指定。
 *
 * 为什么 `version = 1` 且不提供 `fallbackToDestructiveMigration`：契约第 9.1 节明令禁止
 * 破坏性迁移。当前是首个版本，没有历史库需要迁移；从 v2 起每升一版都必须补一条
 * `Migration(n, n+1)`，见 [DatabaseModule] 的说明。
 *
 * `version` 这里写的是字面量而不是常量：`@Database` 的 `version` 是注解参数，
 * Room 的注解处理器在 KSP 阶段直接读取它，字面量可以避免「常量引用解析不到」这类
 * 与业务无关的构建失败。升级时**必须**同时改这里的数字和 [DatabaseModule.MIGRATIONS]。
 */
@Database(
    entities = [
        VideoEntity::class,
        VideoPartEntity::class,
        SubtitleEntity::class,
        TranscriptEntity::class,
        TranscriptSegmentEntity::class,
        DownloadTaskEntity::class,
        DownloadChunkEntity::class,
        SummaryEntity::class,
        ConversationEntity::class,
        MessageEntity::class,
        AiProviderEntity::class,
        ModelConfigEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class BiliMindDatabase : RoomDatabase() {

    abstract fun videoDao(): VideoDao

    abstract fun transcriptDao(): TranscriptDao

    abstract fun downloadDao(): DownloadDao

    abstract fun summaryDao(): SummaryDao

    abstract fun chatDao(): ChatDao

    abstract fun aiProviderDao(): AiProviderDao

    abstract fun modelConfigDao(): ModelConfigDao

    companion object {
        /** 数据库文件名。带后缀是为了让用户数据备份/排查时能一眼认出。 */
        const val NAME: String = "bilimind.db"
    }
}
