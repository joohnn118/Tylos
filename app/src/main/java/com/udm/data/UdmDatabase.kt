package com.udm.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Database(
    entities = [
        DownloadEntity::class,
        DownloadSegmentEntity::class,
        RequestContextEntity::class,
        SpeedSampleEntity::class,
        DownloadEventLogEntity::class,
        ThemeProfileEntity::class,
        BookmarkEntity::class,
        BrowserHistoryEntity::class,
        BrowserTabEntity::class,
        TorrentTaskEntity::class
    ],
    version = 8,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class UdmDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun segmentDao(): SegmentDao
    abstract fun checkpointDao(): CheckpointDao
    abstract fun requestContextDao(): RequestContextDao
    abstract fun analyticsDao(): AnalyticsDao
    abstract fun themeProfileDao(): ThemeProfileDao
    abstract fun browserDao(): BrowserDao
    abstract fun exportDao(): ExportDao
    abstract fun torrentDao(): TorrentDao

    companion object {

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE request_context ADD COLUMN credentialOrigin TEXT")
                db.execSQL("ALTER TABLE request_context ADD COLUMN headerIv BLOB")
                db.execSQL("ALTER TABLE request_context ADD COLUMN cookieIv BLOB")

                db.execSQL("ALTER TABLE browser_bookmark ADD COLUMN faviconUrl TEXT")
                db.execSQL(
                    "DELETE FROM browser_bookmark WHERE id NOT IN (SELECT MIN(id) FROM browser_bookmark GROUP BY url)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_browser_bookmark_url` ON `browser_bookmark` (`url`)"
                )

                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_browser_history_url` ON `browser_history` (`url`)"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `browser_tab` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `position` INTEGER NOT NULL,
                        `url` TEXT NOT NULL,
                        `title` TEXT,
                        `stateBlob` BLOB,
                        `updatedAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_browser_tab_position` ON `browser_tab` (`position`)"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val existingCols = mutableSetOf<String>()
                db.query("PRAGMA table_info(`speed_sample`)").use { cursor ->
                    val nameIdx = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        if (nameIdx != -1) {
                            existingCols.add(cursor.getString(nameIdx))
                        }
                    }
                }

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `speed_sample_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `downloadId` INTEGER NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `bytesPerSecond` INTEGER NOT NULL,
                        `bytesDelta` INTEGER NOT NULL,
                        `networkType` TEXT NOT NULL,
                        `granularity` TEXT NOT NULL
                    )
                    """.trimIndent()
                )

                val idExpr = if ("id" in existingCols) "`id`" else "NULL"
                val deltaExpr = if ("bytesDelta" in existingCols) {
                    "COALESCE(`bytesDelta`, `bytesPerSecond`)"
                } else {
                    "`bytesPerSecond`"
                }
                val networkExpr = if ("networkType" in existingCols) {
                    "COALESCE(`networkType`, 'UNKNOWN')"
                } else {
                    "'UNKNOWN'"
                }
                val granularityExpr = if ("granularity" in existingCols) {
                    "COALESCE(`granularity`, 'SECOND')"
                } else {
                    "'SECOND'"
                }

                db.execSQL(
                    """
                    INSERT INTO `speed_sample_new` (
                        `id`, `downloadId`, `timestamp`, `bytesPerSecond`, `bytesDelta`, `networkType`, `granularity`
                    )
                    SELECT
                        $idExpr, `downloadId`, `timestamp`, `bytesPerSecond`, $deltaExpr, $networkExpr, $granularityExpr
                    FROM `speed_sample`
                    """.trimIndent()
                )

                db.execSQL("DROP TABLE `speed_sample`")
                db.execSQL("ALTER TABLE `speed_sample_new` RENAME TO `speed_sample`")

                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_speed_sample_downloadId` ON `speed_sample` (`downloadId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_speed_sample_timestamp` ON `speed_sample` (`timestamp`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_speed_sample_granularity` ON `speed_sample` (`granularity`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_speed_sample_downloadId_granularity_timestamp` ON `speed_sample` (`downloadId`, `granularity`, `timestamp`)"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `torrent_task` (
                        `downloadId` INTEGER NOT NULL,
                        `infoHash` TEXT NOT NULL,
                        `magnetUri` TEXT,
                        `torrentFilePath` TEXT,
                        `fastResumePath` TEXT,
                        `stagingDirPath` TEXT,
                        `torrentPhase` TEXT NOT NULL,
                        `totalTorrentBytes` INTEGER NOT NULL,
                        `selectedBytes` INTEGER NOT NULL,
                        `uploadedBytes` INTEGER NOT NULL,
                        `downloadRateBytesPerSec` INTEGER NOT NULL,
                        `uploadRateBytesPerSec` INTEGER NOT NULL,
                        `seeders` INTEGER NOT NULL,
                        `peers` INTEGER NOT NULL,
                        `selectedFilesJson` TEXT NOT NULL,
                        `fileCount` INTEGER NOT NULL,
                        `selectedFileCount` INTEGER NOT NULL,
                        `stopSeedingOnComplete` INTEGER NOT NULL,
                        `shareRatioLimit` REAL NOT NULL,
                        `downloadLimitBytesPerSec` INTEGER NOT NULL,
                        `uploadLimitBytesPerSec` INTEGER NOT NULL,
                        `wifiOnlyOverride` INTEGER,
                        `sequentialDownload` INTEGER NOT NULL,
                        `isPublished` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`downloadId`),
                        FOREIGN KEY(`downloadId`) REFERENCES `download`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_torrent_task_infoHash` ON `torrent_task` (`infoHash`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_torrent_task_torrentPhase` ON `torrent_task` (`torrentPhase`)"
                )
            }
        }
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `download` ADD COLUMN `queueOrder` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `download` SET `queueOrder` = `createdAt` WHERE `queueOrder` = 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_queueOrder` ON `download` (`queueOrder`)")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `download` ADD COLUMN `manualOverride` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `download` ADD COLUMN `proxyMode` TEXT NOT NULL DEFAULT 'DEFAULT'")
                db.execSQL("ALTER TABLE `download` ADD COLUMN `proxyHost` TEXT")
                db.execSQL("ALTER TABLE `download` ADD COLUMN `proxyPort` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `download` ADD COLUMN `proxyUsername` TEXT")
                db.execSQL("ALTER TABLE `download` ADD COLUMN `proxyPasswordBlob` TEXT")
            }
        }
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `download` ADD COLUMN `activeDurationMs` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `download` ADD COLUMN `originPageUrl` TEXT")
            }
        }

        val MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8
        )
    }
}

@Module
@InstallIn(SingletonComponent::class)
object DataModule {

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): UdmDatabase =
        Room.databaseBuilder(context, UdmDatabase::class.java, "udm.db")
            .addMigrations(*UdmDatabase.MIGRATIONS)
            .build()

    @Provides fun downloadDao(db: UdmDatabase): DownloadDao = db.downloadDao()
    @Provides fun segmentDao(db: UdmDatabase): SegmentDao = db.segmentDao()
    @Provides fun checkpointDao(db: UdmDatabase): CheckpointDao = db.checkpointDao()
    @Provides fun requestContextDao(db: UdmDatabase): RequestContextDao = db.requestContextDao()
    @Provides fun analyticsDao(db: UdmDatabase): AnalyticsDao = db.analyticsDao()
    @Provides fun themeProfileDao(db: UdmDatabase): ThemeProfileDao = db.themeProfileDao()
    @Provides fun browserDao(db: UdmDatabase): BrowserDao = db.browserDao()
    @Provides fun exportDao(db: UdmDatabase): ExportDao = db.exportDao()
    @Provides fun torrentDao(db: UdmDatabase): TorrentDao = db.torrentDao()
}

