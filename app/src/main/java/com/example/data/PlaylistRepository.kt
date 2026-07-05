package com.example.data

import kotlinx.coroutines.flow.Flow

class PlaylistRepository(private val dao: PlaylistVideoDao) {
    val allVideos: Flow<List<PlaylistVideo>> = dao.getAllVideosFlow()

    suspend fun getVideoList(): List<PlaylistVideo> {
        return dao.getAllVideos()
    }

    suspend fun addVideo(video: PlaylistVideo) {
        dao.insertVideo(video)
    }

    suspend fun addVideos(videos: List<PlaylistVideo>) {
        dao.insertVideos(videos)
    }

    suspend fun deleteVideo(video: PlaylistVideo) {
        dao.deleteVideo(video)
    }

    suspend fun deleteVideoById(id: Int) {
        dao.deleteVideoById(id)
    }

    suspend fun clear() {
        dao.clearPlaylist()
    }

    suspend fun reorderVideos(videos: List<PlaylistVideo>) {
        val updatedList = videos.mapIndexed { index, video ->
            video.copy(sortOrder = index)
        }
        dao.updateVideos(updatedList)
    }
}
