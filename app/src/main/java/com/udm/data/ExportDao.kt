package com.udm.data

import androidx.room.Dao
import androidx.room.Query

@Dao
interface ExportDao {

    @Query("SELECT * FROM download ORDER BY createdAt ASC")
    suspend fun allDownloads(): List<DownloadEntity>

    @Query("SELECT * FROM theme_profile ORDER BY isBuiltIn DESC, updatedAt ASC")
    suspend fun allThemeProfiles(): List<ThemeProfileEntity>
}
