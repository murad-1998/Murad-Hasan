package com.example.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.IBinder
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.PlaylistRepository
import com.example.data.PlaylistVideo
import com.example.service.StreamService
import com.example.service.StreamState
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class StreamViewModel : ViewModel() {

    private val TAG = "StreamViewModel"

    private lateinit var repository: PlaylistRepository
    private var streamService: StreamService? = null
    private var isBound = false

    // UI visible states
    private val _serviceState = MutableStateFlow(StreamState())
    val serviceState: StateFlow<StreamState> = _serviceState.asStateFlow()

    private val _playlistVideos = MutableStateFlow<List<PlaylistVideo>>(emptyList())
    val playlistVideos: StateFlow<List<PlaylistVideo>> = _playlistVideos.asStateFlow()

    // Config states
    private val _rtmpUrl = MutableStateFlow("")
    val rtmpUrl: StateFlow<String> = _rtmpUrl.asStateFlow()

    private val _streamKey = MutableStateFlow("")
    val streamKey: StateFlow<String> = _streamKey.asStateFlow()

    private val _shuffleMode = MutableStateFlow(false)
    val shuffleMode: StateFlow<Boolean> = _shuffleMode.asStateFlow()

    private val _repeatMode = MutableStateFlow(true) // Loop default is true
    val repeatMode: StateFlow<Boolean> = _repeatMode.asStateFlow()

    // Service Connection
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as StreamService.LocalBinder
            streamService = binder.getService()
            isBound = true
            Log.d(TAG, "Service Bound successfully")

            // Collect state updates from service
            viewModelScope.launch {
                streamService?.state?.collect { state ->
                    _serviceState.value = state
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            streamService = null
            isBound = false
            Log.d(TAG, "Service Unbound")
        }
    }

    fun init(context: Context) {
        val database = AppDatabase.getDatabase(context.applicationContext)
        repository = PlaylistRepository(database.playlistVideoDao())

        // Load config from SharedPreferences
        val prefs = context.getSharedPreferences("stream_loop_prefs", Context.MODE_PRIVATE)
        _rtmpUrl.value = prefs.getString("rtmp_url", "") ?: ""
        _streamKey.value = prefs.getString("stream_key", "") ?: ""
        _shuffleMode.value = prefs.getBoolean("shuffle_mode", false)
        _repeatMode.value = prefs.getBoolean("repeat_mode", true)

        // Load videos from DB
        viewModelScope.launch {
            repository.allVideos.collect { list ->
                _playlistVideos.value = list
            }
        }

        // Bind to service
        bindToService(context)
    }

    private fun bindToService(context: Context) {
        val intent = Intent(context, StreamService::class.java)
        context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    fun unbindService(context: Context) {
        if (isBound) {
            context.unbindService(serviceConnection)
            isBound = false
        }
    }

    // --- Configuration Controls ---

    fun updateRtmpUrl(url: String, context: Context) {
        _rtmpUrl.value = url
        val prefs = context.getSharedPreferences("stream_loop_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("rtmp_url", url).apply()
    }

    fun updateStreamKey(key: String, context: Context) {
        _streamKey.value = key
        val prefs = context.getSharedPreferences("stream_loop_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("stream_key", key).apply()
    }

    fun toggleShuffle(context: Context) {
        val newValue = !_shuffleMode.value
        _shuffleMode.value = newValue
        val prefs = context.getSharedPreferences("stream_loop_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("shuffle_mode", newValue).apply()
    }

    fun toggleRepeat(context: Context) {
        val newValue = !_repeatMode.value
        _repeatMode.value = newValue
        val prefs = context.getSharedPreferences("stream_loop_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("repeat_mode", newValue).apply()
    }

    // --- Video Playlist Controls ---

    fun addVideosFromUris(context: Context, uris: List<Uri>) {
        viewModelScope.launch {
            val videosToAdd = mutableListOf<PlaylistVideo>()
            val currentSize = _playlistVideos.value.size

            uris.forEachIndexed { index, uri ->
                try {
                    // Modern Android: persist permission to access this URI anytime (essential for 24/7 background stream!)
                    try {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Persistable permission warning: ${e.message}")
                    }

                    // Resolve metadata
                    val metadata = resolveVideoMetadata(context, uri)
                    val playlistVideo = PlaylistVideo(
                        uriString = uri.toString(),
                        title = metadata.first,
                        duration = metadata.second,
                        sortOrder = currentSize + index
                    )
                    videosToAdd.add(playlistVideo)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load video uri: $uri", e)
                }
            }

            if (videosToAdd.isNotEmpty()) {
                repository.addVideos(videosToAdd)
            }
        }
    }

    fun removeVideo(video: PlaylistVideo) {
        viewModelScope.launch {
            repository.deleteVideo(video)
            // Fix sort orders
            val remaining = _playlistVideos.value.filter { it.id != video.id }
            repository.reorderVideos(remaining)
        }
    }

    fun moveVideoUp(video: PlaylistVideo) {
        val list = _playlistVideos.value.toMutableList()
        val index = list.indexOfFirst { it.id == video.id }
        if (index > 0) {
            val temp = list[index]
            list[index] = list[index - 1]
            list[index - 1] = temp
            viewModelScope.launch {
                repository.reorderVideos(list)
            }
        }
    }

    fun moveVideoDown(video: PlaylistVideo) {
        val list = _playlistVideos.value.toMutableList()
        val index = list.indexOfFirst { it.id == video.id }
        if (index != -1 && index < list.size - 1) {
            val temp = list[index]
            list[index] = list[index + 1]
            list[index + 1] = temp
            viewModelScope.launch {
                repository.reorderVideos(list)
            }
        }
    }

    fun clearPlaylist() {
        viewModelScope.launch {
            repository.clear()
        }
    }

    // --- Stream Service Trigger Intents ---

    fun startStream(context: Context) {
        val intent = Intent(context, StreamService::class.java).apply {
            action = StreamService.ACTION_START
            putExtra(StreamService.EXTRA_URL, _rtmpUrl.value.trim())
            putExtra(StreamService.EXTRA_KEY, _streamKey.value.trim())
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun stopStream(context: Context) {
        val intent = Intent(context, StreamService::class.java).apply {
            action = StreamService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun pauseStream(context: Context) {
        val intent = Intent(context, StreamService::class.java).apply {
            action = StreamService.ACTION_PAUSE
        }
        context.startService(intent)
    }

    fun resumeStream(context: Context) {
        val intent = Intent(context, StreamService::class.java).apply {
            action = StreamService.ACTION_RESUME
        }
        context.startService(intent)
    }

    // --- Helper for Metadata Resolution ---

    private fun resolveVideoMetadata(context: Context, uri: Uri): Pair<String, Long> {
        var title = "Unknown Video"
        var duration = 0L

        try {
            // 1. Query display name
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1 && cursor.moveToFirst()) {
                    title = cursor.getString(nameIndex) ?: "Unknown"
                }
            }

            // 2. Query duration using MediaMetadataRetriever
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            duration = durStr?.toLongOrNull() ?: 0L
            retriever.release()
        } catch (e: Exception) {
            Log.e(TAG, "Metadata resolution error for $uri: ${e.message}")
            // Muted fallback, assign a simple name based on last path segment
            title = uri.lastPathSegment ?: "Video File"
        }

        return Pair(title, duration)
    }
}
