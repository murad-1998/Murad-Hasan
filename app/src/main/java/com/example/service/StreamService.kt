package com.example.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.AppDatabase
import com.example.data.PlaylistRepository
import com.example.data.PlaylistVideo
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.decoder.AudioDecoderInterface
import com.pedro.encoder.input.decoder.VideoDecoderInterface
import com.pedro.library.rtmp.RtmpFromFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.FileDescriptor

class StreamService : Service(), ConnectChecker, VideoDecoderInterface, AudioDecoderInterface {

    private val TAG = "StreamService"
    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "stream_loop_channel"

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private lateinit var repository: PlaylistRepository
    private var rtmpFromFile: RtmpFromFile? = null

    // State management
    private val _state = MutableStateFlow(StreamState())
    val state: StateFlow<StreamState> = _state.asStateFlow()

    // Playlist variables
    private var playlist: List<PlaylistVideo> = emptyList()
    private var currentVideoIndex = -1
    private var currentFileDescriptor: ParcelFileDescriptor? = null

    // Streaming parameters
    private var savedRtmpUrl = ""
    private var savedStreamKey = ""
    private var fullUrl = ""

    // Auto reconnect parameters
    private var isUserStopped = true
    private var reconnectJob: Job? = null
    private var statsJob: Job? = null
    private var timerJob: Job? = null

    inner class LocalBinder : Binder() {
        fun getService(): StreamService = this@StreamService
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate service started")
        val database = AppDatabase.getDatabase(applicationContext)
        repository = PlaylistRepository(database.playlistVideoDao())

        createNotificationChannel()
        // Start foreground immediately to satisfy OS rules
        val initialNotification = buildNotification("Initializing Stream Loop Pro...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        // Initialize RootEncoder RtmpFromFile
        rtmpFromFile = RtmpFromFile(applicationContext, this, this, this)

        // Observe repository changes to keep local playlist in sync
        serviceScope.launch {
            repository.allVideos.collect { list ->
                playlist = list
                Log.d(TAG, "Playlist updated in service: ${playlist.size} videos")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let {
            when (it.action) {
                ACTION_START -> {
                    val url = it.getStringExtra(EXTRA_URL) ?: ""
                    val key = it.getStringExtra(EXTRA_KEY) ?: ""
                    isUserStopped = false
                    startStreaming(url, key)
                }
                ACTION_STOP -> {
                    isUserStopped = true
                    stopStreaming()
                }
                ACTION_PAUSE -> {
                    pauseStreaming()
                }
                ACTION_RESUME -> {
                    resumeStreaming()
                }
            }
        }
        return START_NOT_STICKY
    }

    // --- Core Streaming Controls ---

    private fun startStreaming(url: String, key: String) {
        if (_state.value.isStreaming) {
            Log.d(TAG, "Already streaming, ignoring start request")
            return
        }

        savedRtmpUrl = url
        savedStreamKey = key
        fullUrl = if (key.isEmpty()) url else if (url.endsWith("/")) "$url$key" else "$url/$key"

        serviceScope.launch {
            // Load fresh from DB
            playlist = repository.getVideoList()
            if (playlist.isEmpty()) {
                Log.d(TAG, "Cannot start: playlist is empty")
                _state.update { it.copy(connectionStatus = "Failed: Playlist is empty") }
                updateNotification("Playlist is empty. Add videos first.")
                stopSelf()
                return@launch
            }

            currentVideoIndex = 0
            playVideoAtIndex(currentVideoIndex)
        }
    }

    private fun playVideoAtIndex(index: Int) {
        if (index < 0 || index >= playlist.size) {
            Log.e(TAG, "Invalid video index: $index")
            return
        }

        val video = playlist[index]
        Log.d(TAG, "Playing video at index $index: ${video.title}")

        // Close any open descriptor first
        currentFileDescriptor?.close()

        try {
            val uri = android.net.Uri.parse(video.uriString)

            _state.update {
                it.copy(
                    isStreaming = true,
                    isPaused = false,
                    currentVideo = video,
                    durationMs = video.duration,
                    currentPositionMs = 0,
                    connectionStatus = "Preparing Video..."
                )
            }

            updateNotification("Preparing: ${video.title}")

            // Prepare rtmpFromFile using Context and Uri directly
            val preparedVideo = rtmpFromFile?.prepareVideo(this, uri) ?: false
            val preparedAudio = rtmpFromFile?.prepareAudio(this, uri) ?: false

            if (preparedVideo && preparedAudio) {
                Log.d(TAG, "Video/Audio prepared successfully, starting stream...")
                rtmpFromFile?.startStream(fullUrl)
                startProgressPolling()
            } else {
                Log.e(TAG, "Failed to prepare video or audio for ${video.title}")
                advanceToNextVideo()
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error playing video: ${e.message}", e)
            advanceToNextVideo()
        }
    }

    private fun advanceToNextVideo() {
        if (playlist.isEmpty()) return
        currentVideoIndex = (currentVideoIndex + 1) % playlist.size
        serviceScope.launch {
            delay(1000) // Brief delay to let system settle
            playVideoAtIndex(currentVideoIndex)
        }
    }

    private fun stopStreaming() {
        Log.d(TAG, "Stopping stream")
        stopProgressPolling()
        stopStatsAndTimer()

        rtmpFromFile?.stopStream()
        currentFileDescriptor?.close()
        currentFileDescriptor = null

        _state.update {
            StreamState(
                connectionStatus = "Stopped",
                isStreaming = false
            )
        }

        updateNotification("Streaming Stopped")
        stopForeground(true)
        stopSelf()
    }

    private var pausedPositionSeconds = 0.0

    private fun pauseStreaming() {
        if (_state.value.isStreaming && !_state.value.isPaused) {
            pausedPositionSeconds = rtmpFromFile?.getVideoTime() ?: 0.0
            stopProgressPolling()
            rtmpFromFile?.stopStream()
            _state.update { it.copy(isPaused = true, connectionStatus = "Paused") }
            updateNotification("Paused: ${_state.value.currentVideo?.title ?: ""}")
        }
    }

    private fun resumeStreaming() {
        if (_state.value.isStreaming && _state.value.isPaused) {
            val video = _state.value.currentVideo
            if (video != null) {
                try {
                    val uri = android.net.Uri.parse(video.uriString)
                    val preparedVideo = rtmpFromFile?.prepareVideo(this, uri) ?: false
                    val preparedAudio = rtmpFromFile?.prepareAudio(this, uri) ?: false

                    if (preparedVideo && preparedAudio) {
                        rtmpFromFile?.startStream(fullUrl)
                        rtmpFromFile?.moveTo(pausedPositionSeconds)
                        startProgressPolling()
                        _state.update { it.copy(isPaused = false, connectionStatus = "Connected") }
                        updateNotification("Streaming: ${video.title}")
                    } else {
                        Log.e(TAG, "Failed to prepare video or audio on resume")
                        advanceToNextVideo()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error resuming stream: ${e.message}", e)
                    advanceToNextVideo()
                }
            }
        }
    }

    // --- State Polling ---

    private var progressJob: Job? = null
    private fun startProgressPolling() {
        progressJob?.cancel()
        progressJob = serviceScope.launch {
            while (isActive) {
                rtmpFromFile?.let { rtmp ->
                    if (rtmp.isStreaming) {
                        // getVideoTime returns seconds, convert to MS
                        val posMs = (rtmp.getVideoTime() * 1000).toLong()
                        _state.update {
                            it.copy(currentPositionMs = posMs)
                        }
                    }
                }
                delay(500)
            }
        }
    }

    private fun stopProgressPolling() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun startStatsAndTimer() {
        stopStatsAndTimer()

        // Streaming Duration Timer
        timerJob = serviceScope.launch {
            while (isActive) {
                delay(1000)
                _state.update {
                    it.copy(streamingTimeSeconds = it.streamingTimeSeconds + 1)
                }
            }
        }

        // Live stats polling
        statsJob = serviceScope.launch {
            while (isActive) {
                delay(2000)
                rtmpFromFile?.let { rtmp ->
                    if (rtmp.isStreaming) {
                        _state.update {
                            it.copy(
                                bitrate = rtmp.bitrate.toLong(),
                                fps = 30 // Fallback or standard FPS since we're playing local video
                            )
                        }
                        updateNotification("Streaming: ${_state.value.currentVideo?.title ?: ""} (${rtmp.bitrate / 1000} kbps)")
                    }
                }
            }
        }
    }

    private fun stopStatsAndTimer() {
        timerJob?.cancel()
        timerJob = null
        statsJob?.cancel()
        statsJob = null
    }

    // --- ConnectChecker Callbacks ---

    override fun onConnectionStarted(url: String) {
        Log.d(TAG, "Connection started: $url")
        _state.update { it.copy(connectionStatus = "Connecting...") }
    }

    override fun onConnectionSuccess() {
        Log.d(TAG, "Connection successful")
        _state.update {
            it.copy(
                connectionStatus = "Connected",
                isReconnecting = false,
                reconnectCountdown = 0
            )
        }
        startStatsAndTimer()
    }

    override fun onConnectionFailed(reason: String) {
        Log.e(TAG, "Connection failed: $reason")
        stopStatsAndTimer()
        _state.update { it.copy(connectionStatus = "Failed: $reason") }

        if (!isUserStopped) {
            triggerAutoReconnect()
        }
    }

    override fun onDisconnect() {
        Log.d(TAG, "Disconnected")
        stopStatsAndTimer()
        _state.update { it.copy(connectionStatus = "Disconnected") }

        if (!isUserStopped) {
            triggerAutoReconnect()
        }
    }

    override fun onAuthError() {
        Log.e(TAG, "Auth error")
        _state.update { it.copy(connectionStatus = "Authentication Error") }
    }

    override fun onAuthSuccess() {
        Log.d(TAG, "Auth success")
    }

    override fun onNewBitrate(bitrate: Long) {
        _state.update { it.copy(bitrate = bitrate) }
    }

    private fun triggerAutoReconnect() {
        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            _state.update { it.copy(isReconnecting = true) }
            for (seconds in 5 downTo 1) {
                _state.update { it.copy(reconnectCountdown = seconds) }
                updateNotification("Reconnecting in $seconds s...")
                delay(1000)
            }
            if (!isUserStopped && !_state.value.connectionStatus.equals("Connected", ignoreCase = true)) {
                _state.update { it.copy(connectionStatus = "Reconnecting...") }
                playVideoAtIndex(currentVideoIndex)
            }
        }
    }

    // --- Decoder Callbacks ---

    override fun onVideoDecoderFinished() {
        Log.d(TAG, "onVideoDecoderFinished")
        serviceScope.launch {
            advanceToNextVideo()
        }
    }

    override fun onAudioDecoderFinished() {
        Log.d(TAG, "onAudioDecoderFinished")
        // Typically we rely on video decoder finished to advance,
        // but this confirms audio decoding is also complete.
    }

    // --- Foreground Notification Helper ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Stream Loop Pro Foreground Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows active loop streaming status and controls"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Actions
        val stopIntent = Intent(this, StreamService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(this, StreamService::class.java).apply { action = ACTION_PAUSE }
        val pausePendingIntent = PendingIntent.getService(
            this, 2, pauseIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val resumeIntent = Intent(this, StreamService::class.java).apply { action = ACTION_RESUME }
        val resumePendingIntent = PendingIntent.getService(
            this, 3, resumeIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val isPaused = _state.value.isPaused

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Stream Loop Pro Live")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online) // Built-in camera stream icon
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (isPaused) "Resume" else "Pause",
                if (isPaused) resumePendingIntent else pausePendingIntent
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy service")
        stopProgressPolling()
        stopStatsAndTimer()
        reconnectJob?.cancel()
        serviceScope.cancel()
        rtmpFromFile?.stopStream()
        currentFileDescriptor?.close()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.example.service.ACTION_START"
        const val ACTION_STOP = "com.example.service.ACTION_STOP"
        const val ACTION_PAUSE = "com.example.service.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.service.ACTION_RESUME"

        const val EXTRA_URL = "extra_rtmp_url"
        const val EXTRA_KEY = "extra_stream_key"
    }
}

// State container class
data class StreamState(
    val isStreaming: Boolean = false,
    val isPaused: Boolean = false,
    val currentVideo: PlaylistVideo? = null,
    val currentPositionMs: Long = 0,
    val durationMs: Long = 0,
    val connectionStatus: String = "Idle",
    val bitrate: Long = 0,
    val fps: Int = 30,
    val streamingTimeSeconds: Long = 0,
    val isReconnecting: Boolean = false,
    val reconnectCountdown: Int = 0
)
