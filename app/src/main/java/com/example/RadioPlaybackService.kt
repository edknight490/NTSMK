package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes as ExoAudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class RadioPlaybackService : Service() {

    private val tag = "RadioPlaybackService"
    private val NOTIFICATION_ID = 8888
    private val CHANNEL_ID = "nts_playback_channel"

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var exoPlayer: ExoPlayer? = null
    @Volatile
    private var isPlayerReady = false

    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var shouldBePlaying = false
    @Volatile
    private var isUserInitiatedPlayback = false
    @Volatile
    private var resumeOnFocusGain = false
    @Volatile
    private var isWaitingForRetry = false
    @Volatile
    private var activeNetworkHandle: Long? = null

    private var retryJob: Job? = null
    private var prepareTimeoutJob: Job? = null
    private var bufferingTimeoutJob: Job? = null
    private var progressWatchdogJob: Job? = null
    private var networkSwitchJob: Job? = null
    private var mixtapeMetadataJob: Job? = null
    private var retryAttempt = 0
    private var reconnectWindowStartMs = 0L

    private var currentTitle: String = "NTS Radio"
    private var currentSubtitle: String = "Live Stream"
    private var currentPlaybackState: String = STATE_IDLE

    private var isNoisyReceiverRegistered = false
    private var isNetworkCallbackRegistered = false
    private var cachedAppIconBitmap: Bitmap? = null

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                Log.d(tag, "Audio becoming noisy (headphones unplugged), pausing playback.")
                serviceScope.launch {
                    pausePlayback(fromUser = true)
                }
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                Log.d(tag, "Audio focus lost permanently, pausing playback.")
                resumeOnFocusGain = false
                serviceScope.launch {
                    pausePlayback(fromUser = true)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                Log.d(tag, "Audio focus lost transiently, pausing playback and keeping focus for resume.")
                serviceScope.launch {
                    if (shouldBePlaying) {
                        resumeOnFocusGain = true
                        pauseForTransientFocusLoss()
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                Log.d(tag, "Audio focus lost with ducking permission. Ducking volume...")
                serviceScope.launch {
                    try {
                        exoPlayer?.volume = 0.2f
                    } catch (e: Exception) {
                        Log.e(tag, "Error ducking volume", e)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                Log.d(tag, "Audio focus gained. resumeOnFocusGain=$resumeOnFocusGain")
                serviceScope.launch {
                    try {
                        exoPlayer?.volume = 1.0f
                    } catch (e: Exception) {
                        Log.e(tag, "Error restoring volume", e)
                    }
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        startOrResumePlayback()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(tag, "RadioPlaybackService created")
        RadioPlaybackRepository.ensureInitialized(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        createNotificationChannel()
        setupMediaSession()
        registerNoisyReceiver()

        // Keep notification & MediaSession metadata synchronized with repository item & mixtape show updates
        serviceScope.launch {
            combine(
                RadioPlaybackRepository.currentItem,
                RadioPlaybackRepository.currentMixtapeShowTitle
            ) { item, mixtapeShowTitle ->
                item to mixtapeShowTitle
            }.collect { (item, mixtapeShowTitle) ->
                if (item != null) {
                    updateMediaSessionMetadata(item, mixtapeShowTitle)
                    val repoState = RadioPlaybackRepository.playerState.value
                    if (isUserInitiatedPlayback && repoState != PlayerState.Idle) {
                        val pbState = mapPlayerStateToServiceState(repoState)
                        showForegroundNotification(item.title, resolveItemSubtitle(item, mixtapeShowTitle), pbState)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RadioPlaybackRepository.ensureInitialized(applicationContext)
        val action = intent?.action
        Log.d(tag, "onStartCommand action=$action, shouldBePlaying=$shouldBePlaying")

        if (intent == null) {
            // System restarted START_STICKY service after killing the process
            val wasPlaying = RadioPlaybackRepository.wasPlayingBeforeKill(applicationContext)
            Log.d(tag, "Service restarted by system (intent=null), wasPlaying=$wasPlaying")
            if (wasPlaying) {
                val item = RadioPlaybackRepository.currentItem.value
                    ?: RadioPlaybackRepository.loadSavedItem(applicationContext).also {
                        RadioPlaybackRepository.updateCurrentItem(applicationContext, it)
                    }
                isUserInitiatedPlayback = true
                showForegroundNotification(item.title, item.subtitle, STATE_BUFFERING)
                startOrResumePlayback()
                return START_STICKY
            } else {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        when (action) {
            ACTION_PLAY -> {
                isUserInitiatedPlayback = true
                val item = RadioPlaybackRepository.currentItem.value
                    ?: RadioPlaybackRepository.loadSavedItem(applicationContext)
                showForegroundNotification(item.title, resolveItemSubtitle(item), STATE_BUFFERING)
                startOrResumePlayback()
            }
            ACTION_PAUSE -> {
                val item = RadioPlaybackRepository.currentItem.value
                if (item != null) {
                    showForegroundNotification(item.title, resolveItemSubtitle(item), STATE_PAUSED)
                }
                pausePlayback(fromUser = true)
            }
            ACTION_TOGGLE_PLAY_PAUSE -> {
                isUserInitiatedPlayback = true
                if (shouldBePlaying) {
                    val item = RadioPlaybackRepository.currentItem.value
                    if (item != null) {
                        showForegroundNotification(item.title, resolveItemSubtitle(item), STATE_PAUSED)
                    }
                    pausePlayback(fromUser = true)
                } else {
                    val item = RadioPlaybackRepository.currentItem.value
                        ?: RadioPlaybackRepository.loadSavedItem(applicationContext)
                    showForegroundNotification(item.title, resolveItemSubtitle(item), STATE_BUFFERING)
                    startOrResumePlayback()
                }
            }
            ACTION_PLAY_ITEM -> {
                isUserInitiatedPlayback = true
                val itemId = intent.getIntExtra(EXTRA_ITEM_ID, -1)
                val isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, true)
                val item = RadioPlaybackRepository.findItemById(itemId, isLive)
                    ?: RadioPlaybackRepository.currentItem.value
                    ?: RadioPlaybackRepository.loadSavedItem(applicationContext)
                RadioPlaybackRepository.updateCurrentItem(applicationContext, item)
                showForegroundNotification(item.title, resolveItemSubtitle(item), STATE_BUFFERING)
                playItem(item)
            }
            ACTION_SELECT_ITEM -> {
                val itemId = intent.getIntExtra(EXTRA_ITEM_ID, -1)
                val isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, true)
                val item = RadioPlaybackRepository.findItemById(itemId, isLive)
                if (item != null) {
                    selectItem(item)
                }
            }
            ACTION_NEXT -> {
                skipToNext()
            }
            ACTION_PREVIOUS -> {
                skipToPrevious()
            }
            ACTION_SYNC -> {
                isUserInitiatedPlayback = true
                val item = RadioPlaybackRepository.currentItem.value
                    ?: RadioPlaybackRepository.loadSavedItem(applicationContext)
                showForegroundNotification(item.title, resolveItemSubtitle(item), STATE_BUFFERING)
                playItem(item)
            }
            ACTION_STOP, ACTION_HARD_CLOSE -> {
                Log.d(tag, "ACTION_STOP / HARD_CLOSE triggered - shutting down app")
                triggerHardClose()
                return START_NOT_STICKY
            }
            ACTION_START, ACTION_UPDATE -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: currentTitle
                val subtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: currentSubtitle
                val pbState = intent.getStringExtra(EXTRA_PLAYBACK_STATE) ?: currentPlaybackState
                showForegroundNotification(title, subtitle, pbState)
            }
            else -> {
                val item = RadioPlaybackRepository.currentItem.value
                if (item != null && isUserInitiatedPlayback) {
                    val pbState = mapPlayerStateToServiceState(RadioPlaybackRepository.playerState.value)
                    showForegroundNotification(item.title, resolveItemSubtitle(item), pbState)
                }
            }
        }

        return if (shouldBePlaying) START_STICKY else START_NOT_STICKY
    }

    private fun getPlaybackContext(): Context {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            createAttributionContext("audioPlayback")
        } else {
            this
        }
    }

    private fun setupMediaSession() {
        if (mediaSession != null) return
        val session = MediaSession(getPlaybackContext(), "NtsRadioPlayerSession").apply {
            val activityIntent = Intent(applicationContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                applicationContext,
                99,
                activityIntent,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
            )
            setSessionActivity(pendingIntent)

            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    Log.d(tag, "MediaSession.onPlay() callback")
                    serviceScope.launch {
                        isUserInitiatedPlayback = true
                        val item = RadioPlaybackRepository.currentItem.value
                            ?: RadioPlaybackRepository.loadSavedItem(applicationContext)
                        showForegroundNotification(item.title, item.subtitle, STATE_BUFFERING)
                        startOrResumePlayback()
                    }
                }

                override fun onPause() {
                    Log.d(tag, "MediaSession.onPause() callback")
                    serviceScope.launch {
                        pausePlayback(fromUser = true)
                    }
                }

                override fun onStop() {
                    Log.d(tag, "MediaSession.onStop() callback - hard closing app")
                    serviceScope.launch {
                        triggerHardClose()
                    }
                }

                override fun onSkipToNext() {
                    serviceScope.launch {
                        skipToNext()
                    }
                }

                override fun onSkipToPrevious() {
                    serviceScope.launch {
                        skipToPrevious()
                    }
                }
            })
        }
        mediaSession = session
        mediaSessionToken = session.sessionToken
        RadioPlaybackRepository.currentItem.value?.let { updateMediaSessionMetadata(it) }
    }

    private fun updateMediaSessionState(playerState: PlayerState) {
        val state = when (playerState) {
            PlayerState.Playing -> PlaybackState.STATE_PLAYING
            PlayerState.Loading -> PlaybackState.STATE_PLAYING
            PlayerState.Paused -> PlaybackState.STATE_PAUSED
            is PlayerState.Error -> PlaybackState.STATE_ERROR
            else -> PlaybackState.STATE_NONE
        }

        val position = if (isPlayerReady && playerState == PlayerState.Playing && RadioPlaybackRepository.currentItem.value?.isLive == false) {
            try {
                exoPlayer?.currentPosition ?: 0L
            } catch (e: Exception) {
                0L
            }
        } else {
            0L
        }

        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS

        val stateBuilder = PlaybackState.Builder()
            .setState(state, position, 1.0f)
            .setActions(actions)

        mediaSession?.setPlaybackState(stateBuilder.build())
        mediaSession?.isActive = (
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_PAUSED ||
                state == PlaybackState.STATE_BUFFERING
            )
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = if (drawable.intrinsicWidth <= 0) 512 else drawable.intrinsicWidth
        val height = if (drawable.intrinsicHeight <= 0) 512 else drawable.intrinsicHeight
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun resolveItemSubtitle(
        item: PlayableItem,
        mixtapeShowTitle: String? = RadioPlaybackRepository.currentMixtapeShowTitle.value
    ): String {
        return if (!item.isLive && !mixtapeShowTitle.isNullOrBlank() && mixtapeShowTitle != "...") {
            mixtapeShowTitle
        } else {
            item.subtitle
        }
    }

    private fun getAppIconBitmap(): Bitmap? {
        cachedAppIconBitmap?.let { return it }
        return try {
            val appIconDrawable = packageManager.getApplicationIcon(packageName)
            drawableToBitmap(appIconDrawable).also { cachedAppIconBitmap = it }
        } catch (e: Exception) {
            Log.e(tag, "Error loading app icon bitmap", e)
            null
        }
    }

    private fun updateMediaSessionMetadata(
        item: PlayableItem,
        mixtapeShowTitle: String? = RadioPlaybackRepository.currentMixtapeShowTitle.value
    ) {
        val metadataBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, item.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, resolveItemSubtitle(item, mixtapeShowTitle))
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "NTS Radio")

        getAppIconBitmap()?.let { appIconBitmap ->
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, appIconBitmap)
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, appIconBitmap)
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, appIconBitmap)
        }

        mediaSession?.setMetadata(metadataBuilder.build())
    }

    @OptIn(UnstableApi::class)
    private fun setupExoPlayer() {
        if (exoPlayer != null) return
        val playbackContext = getPlaybackContext()

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("NTS-Radio-Android/1.0")

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val exoAudioAttributes = ExoAudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        exoPlayer = ExoPlayer.Builder(playbackContext)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(playbackContext)
                    .setDataSourceFactory(httpDataSourceFactory)
            )
            .setLoadControl(loadControl)
            .setAudioAttributes(exoAudioAttributes, false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                Log.d(tag, "ExoPlayer STATE_BUFFERING")
                                isPlayerReady = false
                                stopProgressWatchdog()
                                if (shouldBePlaying) {
                                    setStateAndSync(PlayerState.Loading)
                                    startBufferingTimeoutWatchdog()
                                }
                            }
                            Player.STATE_READY -> {
                                Log.d(tag, "ExoPlayer STATE_READY (shouldBePlaying=$shouldBePlaying)")
                                prepareTimeoutJob?.cancel()
                                bufferingTimeoutJob?.cancel()
                                isPlayerReady = true
                                if (!shouldBePlaying) {
                                    playWhenReady = false
                                    stopProgressWatchdog()
                                    setStateAndSync(PlayerState.Paused)
                                    return
                                }
                                retryAttempt = 0
                                reconnectWindowStartMs = 0L
                                volume = 1.0f
                                if (playWhenReady) {
                                    setStateAndSync(PlayerState.Playing)
                                    startProgressWatchdog()
                                }
                            }
                            Player.STATE_ENDED -> {
                                Log.d(tag, "ExoPlayer STATE_ENDED (shouldBePlaying=$shouldBePlaying)")
                                isPlayerReady = false
                                prepareTimeoutJob?.cancel()
                                bufferingTimeoutJob?.cancel()
                                stopProgressWatchdog()
                                if (shouldBePlaying && isUserInitiatedPlayback) {
                                    scheduleReconnect("Stream disconnected. Reconnecting...")
                                } else {
                                    setStateAndSync(PlayerState.Idle)
                                }
                            }
                            Player.STATE_IDLE -> {
                                isPlayerReady = false
                                stopProgressWatchdog()
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying && shouldBePlaying) {
                            prepareTimeoutJob?.cancel()
                            bufferingTimeoutJob?.cancel()
                            retryAttempt = 0
                            reconnectWindowStartMs = 0L
                            isPlayerReady = true
                            setStateAndSync(PlayerState.Playing)
                            startProgressWatchdog()
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Log.e(tag, "ExoPlayer error: code=${error.errorCodeName}, shouldBePlaying=$shouldBePlaying", error)
                        isPlayerReady = false
                        prepareTimeoutJob?.cancel()
                        bufferingTimeoutJob?.cancel()
                        stopProgressWatchdog()
                        if (shouldBePlaying && isUserInitiatedPlayback) {
                            scheduleReconnect("Stream offline or connection failed.")
                        } else {
                            setStateAndSync(PlayerState.Error("Stream offline or connection failed."))
                        }
                    }
                })
            }
    }

    private fun startOrResumePlayback() {
        val current = RadioPlaybackRepository.currentItem.value
            ?: RadioPlaybackRepository.loadSavedItem(applicationContext).also {
                RadioPlaybackRepository.updateCurrentItem(applicationContext, it)
            }
        playItem(current)
    }

    private fun playItem(item: PlayableItem) {
        isUserInitiatedPlayback = true
        shouldBePlaying = true
        resumeOnFocusGain = false
        retryAttempt = 0
        reconnectWindowStartMs = 0L
        RadioPlaybackRepository.setPlayingBeforeKill(applicationContext, true)

        acquirePlaybackLocks()
        registerNetworkCallback()
        requestAudioFocus()
        updateMediaSessionMetadata(item)
        prepareAndStart(item.url)
        if (item.isLive) {
            cancelMixtapeMetadataPolling()
            RadioPlaybackRepository.refreshLiveMetadata()
        } else {
            startMixtapeMetadataPolling(item)
        }
    }

    private fun startMixtapeMetadataPolling(item: PlayableItem) {
        cancelMixtapeMetadataPolling()
        val alias = item.mixtapeAlias ?: return
        RadioPlaybackRepository.refreshMixtapeShowTitle(alias)
        mixtapeMetadataJob = serviceScope.launch {
            while (shouldBePlaying && RadioPlaybackRepository.currentItem.value?.id == item.id && !item.isLive) {
                delay(MIXTAPE_METADATA_POLL_INTERVAL_MS)
                if (shouldBePlaying && RadioPlaybackRepository.currentItem.value?.id == item.id && !item.isLive) {
                    RadioPlaybackRepository.refreshMixtapeShowTitle(alias)
                }
            }
        }
    }

    private fun cancelMixtapeMetadataPolling() {
        mixtapeMetadataJob?.cancel()
        mixtapeMetadataJob = null
    }

    private fun selectItem(item: PlayableItem) {
        val wasActive = shouldBePlaying
        RadioPlaybackRepository.updateCurrentItem(applicationContext, item)
        updateMediaSessionMetadata(item)

        if (wasActive) {
            playItem(item)
        } else {
            isPlayerReady = false
            stopProgressWatchdog()
            try {
                exoPlayer?.playWhenReady = false
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
            } catch (e: Exception) {
                Log.e(tag, "Error resetting exoPlayer in selectItem", e)
            }
            setStateAndSync(PlayerState.Paused)
            if (item.isLive) {
                RadioPlaybackRepository.refreshLiveMetadata()
            } else if (!item.mixtapeAlias.isNullOrEmpty()) {
                RadioPlaybackRepository.refreshMixtapeShowTitle(item.mixtapeAlias)
            }
        }
    }

    private fun skipToNext() {
        val current = RadioPlaybackRepository.currentItem.value ?: return
        val next = RadioPlaybackRepository.getNextItem(current) ?: return
        selectItem(next)
    }

    private fun skipToPrevious() {
        val current = RadioPlaybackRepository.currentItem.value ?: return
        val prev = RadioPlaybackRepository.getPreviousItem(current) ?: return
        selectItem(prev)
    }

    private fun prepareAndStart(url: String) {
        if (!shouldBePlaying) return
        cancelTimeoutsAndRetry()
        acquirePlaybackLocks()
        setStateAndSync(PlayerState.Loading)

        try {
            setupExoPlayer()
            isPlayerReady = false
            exoPlayer?.run {
                stop()
                clearMediaItems()
                setMediaItem(MediaItem.fromUri(Uri.parse(url)))
                volume = 1.0f
                playWhenReady = true
                prepare()
                startPrepareTimeoutWatchdog()
            }
        } catch (e: Exception) {
            Log.e(tag, "Error preparing playback", e)
            isPlayerReady = false
            scheduleReconnect("Failed to prepare stream.")
        }
    }

    private fun startPrepareTimeoutWatchdog() {
        prepareTimeoutJob?.cancel()
        prepareTimeoutJob = serviceScope.launch {
            delay(PREPARE_TIMEOUT_MS)
            if (shouldBePlaying && !isPlayerReady) {
                Log.w(tag, "Prepare timed out after ${PREPARE_TIMEOUT_MS}ms; resetting and scheduling reconnect.")
                try {
                    exoPlayer?.stop()
                    exoPlayer?.clearMediaItems()
                } catch (_: Exception) {
                }
                scheduleReconnect("Connection timed out.")
            }
        }
    }

    private fun startBufferingTimeoutWatchdog() {
        if (bufferingTimeoutJob?.isActive == true) return
        bufferingTimeoutJob = serviceScope.launch {
            delay(BUFFERING_TIMEOUT_MS)
            if (shouldBePlaying && RadioPlaybackRepository.playerState.value == PlayerState.Loading) {
                Log.w(tag, "Buffering stalled for ${BUFFERING_TIMEOUT_MS}ms; resetting and scheduling reconnect.")
                isPlayerReady = false
                try {
                    exoPlayer?.stop()
                    exoPlayer?.clearMediaItems()
                } catch (_: Exception) {
                }
                scheduleReconnect("Stream stalled.")
            }
        }
    }

    private fun startProgressWatchdog() {
        progressWatchdogJob?.cancel()
        progressWatchdogJob = serviceScope.launch {
            var lastPosition = exoPlayer?.currentPosition ?: -1L
            var lastAdvanceMs = System.currentTimeMillis()
            while (shouldBePlaying && isPlayerReady) {
                delay(PROGRESS_CHECK_INTERVAL_MS)
                val player = exoPlayer ?: break
                if (!shouldBePlaying) break
                if (player.isPlaying) {
                    val currentPos = player.currentPosition
                    if (currentPos > lastPosition) {
                        lastPosition = currentPos
                        lastAdvanceMs = System.currentTimeMillis()
                    } else if (System.currentTimeMillis() - lastAdvanceMs >= STALL_THRESHOLD_MS) {
                        Log.w(tag, "Playback position frozen for ${STALL_THRESHOLD_MS}ms; resetting and scheduling reconnect.")
                        isPlayerReady = false
                        try {
                            player.stop()
                            player.clearMediaItems()
                        } catch (_: Exception) {
                        }
                        scheduleReconnect("Stream stalled.")
                        break
                    }
                } else {
                    lastPosition = player.currentPosition
                    lastAdvanceMs = System.currentTimeMillis()
                }
            }
        }
    }

    private fun stopProgressWatchdog() {
        progressWatchdogJob?.cancel()
        progressWatchdogJob = null
    }

    private fun scheduleReconnect(reason: String) {
        if (!shouldBePlaying || !isUserInitiatedPlayback) return
        val now = System.currentTimeMillis()
        if (reconnectWindowStartMs == 0L) {
            reconnectWindowStartMs = now
        }

        if (now - reconnectWindowStartMs >= MAX_RECONNECT_WINDOW_MS) {
            Log.e(tag, "Max reconnect window exceeded ($reason). Stopping retries.")
            shouldBePlaying = false
            isWaitingForRetry = false
            cancelMixtapeMetadataPolling()
            RadioPlaybackRepository.setPlayingBeforeKill(applicationContext, false)
            releasePlaybackLocks()
            unregisterNetworkCallback()
            abandonAudioFocus()
            setStateAndSync(PlayerState.Error(reason))
            return
        }

        val backoffMs = RETRY_DELAYS_MS[retryAttempt.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        retryAttempt++
        Log.d(tag, "Scheduling reconnect attempt #$retryAttempt in ${backoffMs}ms ($reason)")

        // Keep CPU & Wi-Fi awake and keep foreground notification in BUFFERING state during reconnect wait
        acquirePlaybackLocks()
        setStateAndSync(PlayerState.Loading)
        isWaitingForRetry = true

        retryJob?.cancel()
        retryJob = serviceScope.launch {
            delay(backoffMs)
            isWaitingForRetry = false
            val current = RadioPlaybackRepository.currentItem.value
            if (shouldBePlaying && current != null) {
                prepareAndStart(current.url)
            }
        }
    }

    private fun attemptImmediateReconnectFromNetwork() {
        if (!shouldBePlaying || !isWaitingForRetry) return
        Log.d(tag, "Network became available during retry backoff — reconnecting immediately!")
        retryJob?.cancel()
        isWaitingForRetry = false
        val current = RadioPlaybackRepository.currentItem.value ?: return
        prepareAndStart(current.url)
    }

    private fun pausePlayback(fromUser: Boolean) {
        if (fromUser) {
            resumeOnFocusGain = false
        }
        shouldBePlaying = false
        isWaitingForRetry = false
        retryAttempt = 0
        reconnectWindowStartMs = 0L
        cancelTimeoutsAndRetry()
        cancelMixtapeMetadataPolling()
        RadioPlaybackRepository.setPlayingBeforeKill(applicationContext, false, commitSync = true)

        isPlayerReady = false
        try {
            exoPlayer?.playWhenReady = false
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
        } catch (e: Exception) {
            Log.e(tag, "Error stopping exoPlayer on pause", e)
        }

        abandonAudioFocus()
        releasePlaybackLocks()
        unregisterNetworkCallback()
        setStateAndSync(PlayerState.Paused)
    }

    private fun pauseForTransientFocusLoss() {
        shouldBePlaying = false
        isWaitingForRetry = false
        cancelTimeoutsAndRetry()
        cancelMixtapeMetadataPolling()

        try {
            exoPlayer?.playWhenReady = false
            if (exoPlayer?.isPlaying == true) {
                exoPlayer?.pause()
            }
        } catch (e: Exception) {
            Log.e(tag, "Error pausing exoPlayer on transient focus loss", e)
        }
        releasePlaybackLocks()
        setStateAndSync(PlayerState.Paused)
    }

    private fun cancelTimeoutsAndRetry() {
        retryJob?.cancel()
        retryJob = null
        prepareTimeoutJob?.cancel()
        prepareTimeoutJob = null
        bufferingTimeoutJob?.cancel()
        bufferingTimeoutJob = null
        progressWatchdogJob?.cancel()
        progressWatchdogJob = null
        networkSwitchJob?.cancel()
        networkSwitchJob = null
        isWaitingForRetry = false
    }

    private fun setStateAndSync(state: PlayerState) {
        RadioPlaybackRepository.updatePlayerState(state)
        updateMediaSessionState(state)
        val item = RadioPlaybackRepository.currentItem.value
        if (isUserInitiatedPlayback && item != null && state != PlayerState.Idle) {
            showForegroundNotification(item.title, resolveItemSubtitle(item), mapPlayerStateToServiceState(state))
        }
    }

    private fun mapPlayerStateToServiceState(state: PlayerState): String {
        return when (state) {
            PlayerState.Playing -> STATE_PLAYING
            PlayerState.Loading -> STATE_BUFFERING
            PlayerState.Paused -> STATE_PAUSED
            is PlayerState.Error -> STATE_PAUSED
            PlayerState.Idle -> STATE_IDLE
        }
    }

    private fun requestAudioFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attribs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attribs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            focusRequest = request
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let {
                try {
                    audioManager.abandonAudioFocusRequest(it)
                } catch (_: Exception) {
                }
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    private fun acquirePlaybackLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NtsMk:RadioPlaybackWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
                Log.d(tag, "Partial WakeLock acquired.")
            }
        } catch (e: Exception) {
            Log.e(tag, "Error acquiring WakeLock", e)
        }

        try {
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL
                }
                wifiLock = wifiManager?.createWifiLock(lockMode, "NtsMk:RadioPlaybackWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
                Log.d(tag, "WifiLock acquired.")
            }
        } catch (e: Exception) {
            Log.e(tag, "Error acquiring WifiLock", e)
        }
    }

    private fun releasePlaybackLocks() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.d(tag, "Partial WakeLock released.")
            }
        } catch (e: Exception) {
            Log.e(tag, "Error releasing WakeLock", e)
        }

        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
                Log.d(tag, "WifiLock released.")
            }
        } catch (e: Exception) {
            Log.e(tag, "Error releasing WifiLock", e)
        }
    }

    private fun registerNoisyReceiver() {
        if (isNoisyReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_EXPORTED
            )
            isNoisyReceiverRegistered = true
        } catch (e: Exception) {
            Log.e(tag, "Error registering noisy receiver", e)
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!isNoisyReceiverRegistered) return
        try {
            unregisterReceiver(noisyReceiver)
        } catch (e: Exception) {
            Log.e(tag, "Error unregistering noisy receiver", e)
        }
        isNoisyReceiverRegistered = false
    }

    private fun registerNetworkCallback() {
        if (isNetworkCallbackRegistered) return
        val cm = connectivityManager ?: return
        try {
            activeNetworkHandle = cm.activeNetwork?.networkHandle
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val newHandle = network.networkHandle
                    serviceScope.launch {
                        val previousHandle = activeNetworkHandle
                        activeNetworkHandle = newHandle
                        if (!shouldBePlaying || !isUserInitiatedPlayback) return@launch

                        if (isWaitingForRetry) {
                            retryAttempt = 0
                            attemptImmediateReconnectFromNetwork()
                        } else if (previousHandle != null && previousHandle != newHandle) {
                            Log.d(tag, "Active default network switched ($previousHandle -> $newHandle) — refreshing stream.")
                            networkSwitchJob?.cancel()
                            networkSwitchJob = serviceScope.launch {
                                delay(300L)
                                val current = RadioPlaybackRepository.currentItem.value
                                if (shouldBePlaying && current != null) {
                                    retryAttempt = 0
                                    prepareAndStart(current.url)
                                }
                            }
                        } else if (RadioPlaybackRepository.playerState.value == PlayerState.Loading && !isPlayerReady) {
                            Log.d(tag, "Network available while buffering — reconnecting immediately.")
                            networkSwitchJob?.cancel()
                            networkSwitchJob = serviceScope.launch {
                                delay(200L)
                                val current = RadioPlaybackRepository.currentItem.value
                                if (shouldBePlaying && current != null && !isPlayerReady) {
                                    retryAttempt = 0
                                    prepareAndStart(current.url)
                                }
                            }
                        }
                    }
                }

                override fun onLost(network: Network) {
                    val lostHandle = network.networkHandle
                    serviceScope.launch {
                        if (activeNetworkHandle == lostHandle) {
                            activeNetworkHandle = null
                            Log.d(tag, "Active default network lost ($lostHandle).")
                        }
                    }
                }
            }
            networkCallback = callback
            cm.registerDefaultNetworkCallback(callback)
            isNetworkCallbackRegistered = true
        } catch (e: Exception) {
            Log.e(tag, "Error registering NetworkCallback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        if (!isNetworkCallbackRegistered) return
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (e: Exception) {
            Log.e(tag, "Error unregistering NetworkCallback", e)
        }
        networkCallback = null
        activeNetworkHandle = null
        isNetworkCallbackRegistered = false
    }

    private fun showForegroundNotification(title: String, subtitle: String, playbackState: String) {
        currentTitle = title
        currentSubtitle = subtitle
        currentPlaybackState = playbackState

        val context = applicationContext
        val notificationIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

        val immutableFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            notificationIntent,
            immutableFlags
        )

        val playServiceIntent = Intent(context, RadioPlaybackService::class.java).apply {
            action = ACTION_PLAY
        }
        val playPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, 10, playServiceIntent, immutableFlags)
        } else {
            PendingIntent.getService(context, 10, playServiceIntent, immutableFlags)
        }

        val pauseServiceIntent = Intent(context, RadioPlaybackService::class.java).apply {
            action = ACTION_PAUSE
        }
        val pausePendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, 11, pauseServiceIntent, immutableFlags)
        } else {
            PendingIntent.getService(context, 11, pauseServiceIntent, immutableFlags)
        }

        val stopServiceIntent = Intent(context, RadioPlaybackService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            context,
            12,
            stopServiceIntent,
            immutableFlags
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val isPaused = (playbackState == STATE_PAUSED)
        val isBuffering = (playbackState == STATE_BUFFERING)

        val displayText = if (isBuffering) {
            if (subtitle.isNotEmpty()) "$subtitle • Buffering..." else "Buffering..."
        } else if (isPaused) {
            if (subtitle.isNotEmpty()) "$subtitle • Paused" else "Paused"
        } else {
            subtitle
        }

        builder
            .setContentTitle(title)
            .setContentText(displayText)
            .setSmallIcon(if (isPaused) R.drawable.ic_media_play else R.drawable.ic_media_pause)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        // Action 0: Toggle Play / Pause (Buffering shows Pause icon per user preference)
        if (isPaused) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_media_play),
                    "Play",
                    playPendingIntent
                ).build()
            )
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_media_pause),
                    "Pause",
                    pausePendingIntent
                ).build()
            )
        }

        // Action 1: Stop (hard close)
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_media_stop),
                "Stop",
                stopPendingIntent
            ).build()
        )

        val mediaStyle = Notification.MediaStyle()
        (mediaSession?.sessionToken ?: mediaSessionToken)?.let { token ->
            mediaStyle.setMediaSession(token)
        }
        mediaStyle.setShowActionsInCompactView(0, 1)
        builder.setStyle(mediaStyle)

        val notification = builder.build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            Log.d(tag, "startForeground called successfully. state=$playbackState")
        } catch (e: Exception) {
            Log.e(tag, "Error starting foreground service", e)
        }
    }

    private fun stopForegroundService() {
        Log.d(tag, "Stopping foreground service")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    private fun cleanupPlaybackResources() {
        shouldBePlaying = false
        isUserInitiatedPlayback = false
        resumeOnFocusGain = false
        cancelTimeoutsAndRetry()
        cancelMixtapeMetadataPolling()
        abandonAudioFocus()
        releasePlaybackLocks()
        unregisterNetworkCallback()
        unregisterNoisyReceiver()

        isPlayerReady = false
        try {
            exoPlayer?.stop()
            exoPlayer?.release()
        } catch (e: Exception) {
            Log.e(tag, "Error releasing exoPlayer", e)
        }
        exoPlayer = null

        try {
            val stateBuilder = PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                .setActions(0)
            mediaSession?.setPlaybackState(stateBuilder.build())
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (e: Exception) {
            Log.e(tag, "Error releasing mediaSession", e)
        }
        mediaSession = null
        mediaSessionToken = null
    }

    private fun triggerHardClose() {
        Log.d(tag, "triggerHardClose initiated - closing app completely")
        RadioPlaybackRepository.setPlayingBeforeKill(applicationContext, false, commitSync = true)
        RadioPlaybackRepository.updatePlayerState(PlayerState.Idle)
        cleanupPlaybackResources()

        try {
            val stopIntent = Intent("com.example.ACTION_HARD_CLOSE").apply {
                setPackage(packageName)
            }
            sendBroadcast(stopIntent)
        } catch (e: Exception) {
            Log.e(tag, "Error sending stop broadcast", e)
        }

        stopForegroundService()

        try {
            MainActivity.instance?.get()?.let { act ->
                act.finishAffinity()
                act.finishAndRemoveTask()
            }
        } catch (e: Exception) {
            Log.e(tag, "Error finishing activity", e)
        }

        Handler(Looper.getMainLooper()).postDelayed({
            Process.killProcess(Process.myPid())
            System.exit(0)
        }, 150)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(tag, "onTaskRemoved called - keeping service alive in background if active (shouldBePlaying=$shouldBePlaying)")
        // Maintain background playback and device controls when task is removed from recents.
        // Hard close only occurs when the stop button is pressed on device controls.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.d(tag, "RadioPlaybackService onDestroy")
        cleanupPlaybackResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Radio Playback",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Displays playback status and device media controls."
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(channel)
                Log.d(tag, "Notification channel created")
            }
        }
    }

    companion object {
        const val ACTION_START = "com.example.action.START"
        const val ACTION_UPDATE = "com.example.action.UPDATE"
        const val ACTION_PLAY = "com.example.action.PLAY"
        const val ACTION_PAUSE = "com.example.action.PAUSE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.example.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_PLAY_ITEM = "com.example.action.PLAY_ITEM"
        const val ACTION_SELECT_ITEM = "com.example.action.SELECT_ITEM"
        const val ACTION_NEXT = "com.example.action.NEXT"
        const val ACTION_PREVIOUS = "com.example.action.PREVIOUS"
        const val ACTION_SYNC = "com.example.action.SYNC"
        const val ACTION_STOP = "com.example.action.STOP"
        const val ACTION_HARD_CLOSE = "com.example.action.HARD_CLOSE"

        const val EXTRA_TITLE = "com.example.extra.TITLE"
        const val EXTRA_SUBTITLE = "com.example.extra.SUBTITLE"
        const val EXTRA_PLAYBACK_STATE = "com.example.extra.PLAYBACK_STATE"
        const val EXTRA_ITEM_ID = "com.example.extra.ITEM_ID"
        const val EXTRA_IS_LIVE = "com.example.extra.IS_LIVE"

        const val STATE_PLAYING = "PLAYING"
        const val STATE_PAUSED = "PAUSED"
        const val STATE_BUFFERING = "BUFFERING"
        const val STATE_IDLE = "IDLE"

        private const val PREPARE_TIMEOUT_MS = 10_000L
        private const val BUFFERING_TIMEOUT_MS = 12_000L
        private const val PROGRESS_CHECK_INTERVAL_MS = 4_000L
        private const val STALL_THRESHOLD_MS = 12_000L
        private const val HTTP_CONNECT_TIMEOUT_MS = 8_000
        private const val HTTP_READ_TIMEOUT_MS = 10_000
        private const val MIN_BUFFER_MS = 15_000
        private const val MAX_BUFFER_MS = 30_000
        private const val BUFFER_FOR_PLAYBACK_MS = 1_500
        private const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 3_000
        private const val MIXTAPE_METADATA_POLL_INTERVAL_MS = 180_000L
        private const val MAX_RECONNECT_WINDOW_MS = 10 * 60 * 1000L // 10 minutes
        private val RETRY_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)

        @Volatile
        var mediaSessionToken: MediaSession.Token? = null
    }
}
