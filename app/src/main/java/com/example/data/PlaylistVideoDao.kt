package com.example.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface PlaylistVideoDao {
    @Query("SELECT * FROM playlist_videos ORDER BY sortOrder ASC")
    fun getAllVideosFlow(): Flow<List<PlaylistVideo>>

    @Query("SELECT * FROM playlist_videos ORDER BY sortOrder ASC")
    suspend fun getAllVideos(): List<PlaylistVideo>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVideo(video: PlaylistVideo)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVideos(videos: List<PlaylistVideo>)

    @Update
    suspend fun updateVideos(videos: List<PlaylistVideo>)

    @Delete
    suspend fun deleteVideo(video: PlaylistVideo)

    @Query("DELETE FROM playlist_videos WHERE id = :id")
    suspend fun deleteVideoById(id: Int)

    @Query("DELETE FROM playlist_videos")
    suspend fun clearPlaylist()
}
