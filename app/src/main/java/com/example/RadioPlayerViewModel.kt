package com.example

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class RadioPlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val tag = "RadioPlayerViewModel"
    private val audioManager = application.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    val liveChannels: StateFlow<List<PlayableItem>> = RadioPlaybackRepository.liveChannels
    val mixtapes: List<PlayableItem> = RadioPlaybackRepository.mixtapes
    val currentItem: StateFlow<PlayableItem?> = RadioPlaybackRepository.currentItem
    val currentMixtapeShowTitle: StateFlow<String?> = RadioPlaybackRepository.currentMixtapeShowTitle
    val playerState: StateFlow<PlayerState> = RadioPlaybackRepository.playerState
    val isRefreshing: StateFlow<Boolean> = RadioPlaybackRepository.isRefreshing

    private val _volume = MutableStateFlow(0.8f)
    val volume: StateFlow<Float> = _volume.asStateFlow()

    private var lastNonZeroVolume: Float = 0.8f
    private var isVolumeReceiverRegistered = false

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val vol = currentVolume.toFloat() / maxVolume
                _volume.value = vol
                if (vol > 0f) {
                    lastNonZeroVolume = vol
                }
            }
        }
    }

    init {
        RadioPlaybackRepository.ensureInitialized(application)

        // Initialize volume state with current device media volume
        try {
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val initialVolume = currentVolume.toFloat() / maxVolume
            _volume.value = initialVolume
            if (initialVolume > 0f) {
                lastNonZeroVolume = initialVolume
            }

            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            ContextCompat.registerReceiver(
                application,
                volumeReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isVolumeReceiverRegistered = true
        } catch (e: Exception) {
            Log.e(tag, "Error registering volume receiver", e)
        }
    }

    private fun sendServiceCommand(action: String, item: PlayableItem? = null) {
        val context = getApplication<Application>()
        val intent = Intent(context, RadioPlaybackService::class.java).apply {
            this.action = action
            if (item != null) {
                putExtra(RadioPlaybackService.EXTRA_ITEM_ID, item.id)
                putExtra(RadioPlaybackService.EXTRA_IS_LIVE, item.isLive)
            }
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            Log.e(tag, "Failed to send command $action to RadioPlaybackService", e)
        }
    }

    fun selectItem(item: PlayableItem) {
        val state = playerState.value
        val wasPlaying = state == PlayerState.Playing || state == PlayerState.Loading
        if (wasPlaying) {
            sendServiceCommand(RadioPlaybackService.ACTION_PLAY_ITEM, item)
        } else {
            RadioPlaybackRepository.updateCurrentItem(getApplication(), item)
            RadioPlaybackRepository.updatePlayerState(PlayerState.Paused)
            if (item.isLive) {
                refreshLiveMetadata()
            } else if (!item.mixtapeAlias.isNullOrEmpty()) {
                RadioPlaybackRepository.refreshMixtapeShowTitle(item.mixtapeAlias)
            }
        }
    }

    fun playImmediately(item: PlayableItem) {
        sendServiceCommand(RadioPlaybackService.ACTION_PLAY_ITEM, item)
        if (item.isLive) {
            refreshLiveMetadata()
        }
    }

    fun skipToNext() {
        val current = currentItem.value ?: return
        val next = RadioPlaybackRepository.getNextItem(current) ?: return
        selectItem(next)
    }

    fun skipToPrevious() {
        val current = currentItem.value ?: return
        val prev = RadioPlaybackRepository.getPreviousItem(current) ?: return
        selectItem(prev)
    }

    fun togglePlayPause() {
        val current = currentItem.value ?: return
        when (playerState.value) {
            PlayerState.Playing, PlayerState.Loading -> {
                sendServiceCommand(RadioPlaybackService.ACTION_PAUSE)
            }
            PlayerState.Paused, PlayerState.Idle, is PlayerState.Error -> {
                sendServiceCommand(RadioPlaybackService.ACTION_PLAY_ITEM, current)
                if (current.isLive) {
                    refreshLiveMetadata()
                }
            }
        }
    }

    fun play() {
        val current = currentItem.value ?: return
        if (playerState.value != PlayerState.Playing && playerState.value != PlayerState.Loading) {
            sendServiceCommand(RadioPlaybackService.ACTION_PLAY_ITEM, current)
            if (current.isLive) {
                refreshLiveMetadata()
            }
        }
    }

    fun pause() {
        if (playerState.value == PlayerState.Playing || playerState.value == PlayerState.Loading) {
            sendServiceCommand(RadioPlaybackService.ACTION_PAUSE)
        }
    }

    fun setVolume(vol: Float) {
        val clamped = vol.coerceIn(0f, 1f)
        _volume.value = clamped
        if (clamped > 0f) {
            lastNonZeroVolume = clamped
        }
        try {
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetIndex = (clamped * maxVolume).toInt()
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0)
        } catch (e: Exception) {
            Log.e(tag, "Error setting system volume", e)
        }
    }

    fun toggleMute() {
        val current = _volume.value
        if (current > 0f) {
            lastNonZeroVolume = current
            setVolume(0f)
        } else {
            setVolume(lastNonZeroVolume)
        }
    }

    fun sync() {
        val current = currentItem.value ?: return
        Log.d(tag, "Syncing live head...")
        sendServiceCommand(RadioPlaybackService.ACTION_SYNC, current)
        if (current.isLive) {
            refreshLiveMetadata()
        }
    }

    fun refreshLiveMetadata(force: Boolean = false) {
        RadioPlaybackRepository.refreshLiveMetadata(force)
    }

    fun refreshAllMetadata(force: Boolean = false) {
        RadioPlaybackRepository.refreshCurrentAndLiveMetadata(force)
    }

    fun hardCloseApp() {
        Log.d(tag, "hardCloseApp requested - delegating shutdown to RadioPlaybackService")
        val context = getApplication<Application>()
        val stopServiceIntent = Intent(context, RadioPlaybackService::class.java).apply {
            action = RadioPlaybackService.ACTION_STOP
        }
        try {
            context.startService(stopServiceIntent)
        } catch (e: Exception) {
            Log.e(tag, "Error stopping service during hardCloseApp", e)
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Only clean up UI-scoped volume listener; never tear down RadioPlaybackService
        // so background playback survives Activity destruction or aggressive OS trimming.
        if (isVolumeReceiverRegistered) {
            try {
                getApplication<Application>().unregisterReceiver(volumeReceiver)
            } catch (e: Exception) {
                Log.e(tag, "Error unregistering volume receiver", e)
            }
            isVolumeReceiverRegistered = false
        }
    }
}
