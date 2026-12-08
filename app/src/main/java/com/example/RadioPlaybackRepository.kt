package com.example

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

sealed interface PlayerState {
    object Idle : PlayerState
    object Loading : PlayerState
    object Playing : PlayerState
    object Paused : PlayerState
    data class Error(val message: String) : PlayerState
}

data class PlayableItem(
    val id: Int,
    val title: String,
    val subtitle: String,
    val url: String,
    val isLive: Boolean,
    val upNext: String? = null,
    val imageUrl: String? = null,
    val mixtapeAlias: String? = null
)

object RadioPlaybackRepository {

    private const val TAG = "RadioPlaybackRepo"
    private const val PREFS_NAME = "nts_player_prefs"
    private const val KEY_LAST_PLAYED_ID = "last_played_id"
    private const val KEY_LAST_PLAYED_IS_LIVE = "last_played_is_live"
    private const val KEY_WAS_PLAYING_BEFORE_KILL = "was_playing_before_kill"
    private const val KEY_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
    private const val METADATA_THROTTLE_MS = 30_000L

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var isInitialized = false

    @Volatile
    private var lastMetadataFetchTime = 0L

    @Volatile
    private var isRefreshingLiveMetadata = false

    @Volatile
    private var isRefreshingMixtapeMetadata = false

    @Volatile
    private var isUiInForeground = false

    private fun updateRefreshingState() {
        _isRefreshing.value = isRefreshingLiveMetadata || isRefreshingMixtapeMetadata
    }

    fun setUiInForeground(inForeground: Boolean) {
        val wasInForeground = isUiInForeground
        isUiInForeground = inForeground
        if (inForeground && !wasInForeground && isInitialized) {
            refreshCurrentAndLiveMetadata()
        }
    }

    private val _liveChannels = MutableStateFlow(
        listOf(
            PlayableItem(
                id = 1,
                title = "NTS Radio Channel 1",
                subtitle = "Live broadcast from London, Los Angeles, and beyond.",
                url = "https://stream-relay-geo.ntslive.net/stream",
                isLive = true,
                upNext = "Up Next on Channel 1"
            ),
            PlayableItem(
                id = 2,
                title = "NTS Radio Channel 2",
                subtitle = "Live broadcast of alternative music from around the globe.",
                url = "https://stream-relay-geo.ntslive.net/stream2",
                isLive = true,
                upNext = "Up Next on Channel 2"
            )
        )
    )
    val liveChannels: StateFlow<List<PlayableItem>> = _liveChannels.asStateFlow()

    val mixtapes = listOf(
        PlayableItem(
            id = 3,
            title = "Poolside",
            subtitle = "Balearic, boogie, and sophisti-pop",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape4",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/4bd68475-5fb4-457c-9a16-0ae353962c10_1542844800.png",
            mixtapeAlias = "poolside"
        ),
        PlayableItem(
            id = 4,
            title = "Slow Focus",
            subtitle = "Ambient, drone, and beatless calm",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/939bd1f4-490e-40f8-99ed-90c36bb7546e_1542844800.png",
            mixtapeAlias = "slow-focus"
        ),
        PlayableItem(
            id = 5,
            title = "Low Key",
            subtitle = "Lo-fi hip-hop and smooth slow jams",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape2",
            isLive = false,
            imageUrl = "https://media2.ntslive.co.uk/crop/128x128/84f68576-4bd8-40b2-a333-30a1884ef307_1626134400.png",
            mixtapeAlias = "100-percent-hip-hop"
        ),
        PlayableItem(
            id = 6,
            title = "Memory Lane",
            subtitle = "Psychedelia, folk, and garage rock",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape6",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/b38d4552-08bb-4ce4-b431-3c722ba740c8_1560470400.png",
            mixtapeAlias = "memory-lane"
        ),
        PlayableItem(
            id = 7,
            title = "4 To The Floor",
            subtitle = "Classic house, techno, and disco",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape5",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/4a8a020c-855d-41eb-890b-2f374a5c3179_1542844800.png",
            mixtapeAlias = "4-to-the-floor"
        ),
        PlayableItem(
            id = 8,
            title = "Island Time",
            subtitle = "Roots reggae, dub, and lovers rock",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape21",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/da1ded99-fef8-4c7e-9dfa-e8aaed4d503c_1590537600.png",
            mixtapeAlias = "island-time"
        ),
        PlayableItem(
            id = 9,
            title = "The Tube",
            subtitle = "Post-punk, industrial, and more",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape26",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/477d4fbf-d609-48ca-9155-940c8b57be70_1626134400.png",
            mixtapeAlias = "the-tube"
        ),
        PlayableItem(
            id = 10,
            title = "Sheet Music",
            subtitle = "Classical and contemporary",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape35",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/2ba19a01-8050-4ed9-b339-d712b0b036b8_1668038400.png",
            mixtapeAlias = "sheet-music"
        ),
        PlayableItem(
            id = 11,
            title = "Feelings",
            subtitle = "Gospel, boogie, and soul",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape27",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/7669d8d3-e277-4ccd-a945-2743bf2ea358_1626134400.png",
            mixtapeAlias = "feelings"
        ),
        PlayableItem(
            id = 12,
            title = "Expansions",
            subtitle = "Jazz and its many variations",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape3",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/f521368c-9b2f-413f-bd70-9d77658a827b_1542844800.png",
            mixtapeAlias = "expansions"
        ),
        PlayableItem(
            id = 13,
            title = "Rap House",
            subtitle = "Non-stop rap, trap, and drill",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape22",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/63561375-b38e-4b72-908e-d494c6bf6535_1542844800.png",
            mixtapeAlias = "rap-house"
        ),
        PlayableItem(
            id = 14,
            title = "Labyrinth",
            subtitle = "Breaks, techno, and electronics",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape31",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/4f2070c2-e66a-4afc-8988-57933a6a33fe_1638230400.png",
            mixtapeAlias = "labyrinth"
        ),
        PlayableItem(
            id = 15,
            title = "Sweat",
            subtitle = "International party music",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape24",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/5012a9b1-2f62-4a1f-ae2b-61604306de0e_1622592000.png",
            mixtapeAlias = "sweat"
        ),
        PlayableItem(
            id = 16,
            title = "Otaku",
            subtitle = "Video game and anime soundtracks",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape36",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/bb218e69-8c0e-4cc9-9094-7527db53aa6c_1668038400.png",
            mixtapeAlias = "otaku"
        ),
        PlayableItem(
            id = 17,
            title = "The Pit",
            subtitle = "Metal and all its subgenres",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape34",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/8c638d1c-8728-4f9b-9ae2-2f1975d61cf6_1668038400.png",
            mixtapeAlias = "the-pit"
        ),
        PlayableItem(
            id = 18,
            title = "Field Recordings",
            subtitle = "Natural ambient sounds",
            url = "https://stream-mixtape-geo.ntslive.net/mixtape23",
            isLive = false,
            imageUrl = "https://media.ntslive.co.uk/crop/128x128/6790fb8c-fd67-428d-8e88-50296d89ddeb_1622592000.png",
            mixtapeAlias = "field-recordings"
        )
    )

    private val _currentItem = MutableStateFlow<PlayableItem?>(null)
    val currentItem: StateFlow<PlayableItem?> = _currentItem.asStateFlow()

    private val _currentMixtapeShowTitle = MutableStateFlow<String?>(null)
    val currentMixtapeShowTitle: StateFlow<String?> = _currentMixtapeShowTitle.asStateFlow()

    private val _playerState = MutableStateFlow<PlayerState>(PlayerState.Idle)
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    fun ensureInitialized(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            val appContext = context.applicationContext
            if (_currentItem.value == null) {
                _currentItem.value = loadSavedItem(appContext)
            }
            isInitialized = true
            startMetadataScheduler()
            refreshLiveMetadata()
            _currentItem.value?.let { item ->
                if (!item.isLive && !item.mixtapeAlias.isNullOrEmpty()) {
                    refreshMixtapeShowTitle(item.mixtapeAlias)
                }
            }
        }
    }

    fun findItemById(id: Int, isLive: Boolean? = null): PlayableItem? {
        return when (isLive) {
            true -> _liveChannels.value.find { it.id == id }
            false -> mixtapes.find { it.id == id }
            null -> _liveChannels.value.find { it.id == id } ?: mixtapes.find { it.id == id }
        }
    }

    fun loadSavedItem(context: Context): PlayableItem {
        var initialItem: PlayableItem? = null
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_LAST_PLAYED_ID)) {
                val lastId = prefs.getInt(KEY_LAST_PLAYED_ID, 1)
                val isLive = prefs.getBoolean(KEY_LAST_PLAYED_IS_LIVE, true)
                initialItem = findItemById(lastId, isLive)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading last played item from prefs", e)
        }
        return initialItem ?: _liveChannels.value[0]
    }

    fun saveCurrentItem(context: Context, item: PlayableItem) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putInt(KEY_LAST_PLAYED_ID, item.id)
                .putBoolean(KEY_LAST_PLAYED_IS_LIVE, item.isLive)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error saving current item to prefs", e)
        }
    }

    fun setPlayingBeforeKill(context: Context, isPlaying: Boolean, commitSync: Boolean = false) {
        try {
            val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WAS_PLAYING_BEFORE_KILL, isPlaying)
            if (commitSync) {
                editor.commit()
            } else {
                editor.apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving wasPlayingBeforeKill flag", e)
        }
    }

    fun wasPlayingBeforeKill(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAS_PLAYING_BEFORE_KILL, false)
        } catch (e: Exception) {
            false
        }
    }

    fun hasAskedNotificationPermission(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false)
        } catch (e: Exception) {
            false
        }
    }

    fun markNotificationPermissionAsked(context: Context) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, true)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error saving notification permission flag", e)
        }
    }

    fun updateCurrentItem(context: Context, item: PlayableItem) {
        val previous = _currentItem.value
        if (previous?.id != item.id || item.isLive) {
            _currentMixtapeShowTitle.value = null
        }
        _currentItem.value = item
        saveCurrentItem(context, item)
    }

    fun refreshMixtapeShowTitle(alias: String, trackRefreshing: Boolean = false) {
        if (trackRefreshing) {
            synchronized(this) {
                isRefreshingMixtapeMetadata = true
                updateRefreshingState()
            }
        }
        repoScope.launch {
            var connection: HttpURLConnection? = null
            try {
                Log.d(TAG, "Fetching current show title from Firestore for mixtape: $alias")
                val url = URL("https://firestore.googleapis.com/v1/projects/nts-ios-app/databases/(default)/documents:runQuery")
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                }

                val queryBody = JSONObject().apply {
                    put("structuredQuery", JSONObject().apply {
                        put("from", JSONArray().put(JSONObject().put("collectionId", "mixtape_titles")))
                        put("where", JSONObject().apply {
                            put("fieldFilter", JSONObject().apply {
                                put("field", JSONObject().put("fieldPath", "mixtape_alias"))
                                put("op", "EQUAL")
                                put("value", JSONObject().put("stringValue", alias))
                            })
                        })
                        put("orderBy", JSONArray().put(
                            JSONObject().apply {
                                put("field", JSONObject().put("fieldPath", "started_at"))
                                put("direction", "DESCENDING")
                            }
                        ))
                        put("limit", 1)
                    })
                }

                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(queryBody.toString())
                    writer.flush()
                }

                val responseCode = connection.responseCode
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    val response = BufferedReader(InputStreamReader(connection.inputStream)).use { reader ->
                        buildString {
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                append(line)
                            }
                        }
                    }

                    val jsonArray = JSONArray(response)
                    var retrievedTitle: String? = null
                    if (jsonArray.length() > 0) {
                        val first = jsonArray.optJSONObject(0)
                        val document = first?.optJSONObject("document")
                        val fields = document?.optJSONObject("fields")
                        val title = fields?.optJSONObject("title")?.optString("stringValue")?.trim()
                        if (!title.isNullOrEmpty()) {
                            retrievedTitle = title
                        }
                    }

                    if (_currentItem.value?.mixtapeAlias == alias) {
                        if (retrievedTitle != null) {
                            _currentMixtapeShowTitle.value = retrievedTitle
                            Log.d(TAG, "Mixtape show title for $alias: $retrievedTitle")
                        } else {
                            Log.w(TAG, "No mixtape show title returned for $alias")
                            handleMixtapeMetadataFetchError(alias)
                        }
                    }
                } else {
                    Log.e(TAG, "Failed to fetch mixtape show title for $alias, HTTP $responseCode")
                    handleMixtapeMetadataFetchError(alias)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error fetching mixtape show title for $alias", e)
                handleMixtapeMetadataFetchError(alias)
            } finally {
                connection?.disconnect()
                if (trackRefreshing) {
                    synchronized(this@RadioPlaybackRepository) {
                        isRefreshingMixtapeMetadata = false
                        updateRefreshingState()
                    }
                }
            }
        }
    }

    private fun handleMixtapeMetadataFetchError(alias: String) {
        if (_currentItem.value?.mixtapeAlias != alias) return
        val existing = _currentMixtapeShowTitle.value
        val hasRealTitle = !existing.isNullOrBlank() && existing != "..."
        if (!hasRealTitle) {
            _currentMixtapeShowTitle.value = "..."
        }
    }

    fun updatePlayerState(state: PlayerState) {
        _playerState.value = state
    }

    fun getNextItem(current: PlayableItem): PlayableItem? {
        return if (current.isLive) {
            val channels = _liveChannels.value
            if (channels.isNotEmpty()) {
                val idx = channels.indexOfFirst { it.id == current.id }
                if (idx != -1) channels[(idx + 1) % channels.size] else channels[0]
            } else null
        } else {
            if (mixtapes.isNotEmpty()) {
                val idx = mixtapes.indexOfFirst { it.id == current.id }
                if (idx != -1) mixtapes[(idx + 1) % mixtapes.size] else mixtapes[0]
            } else null
        }
    }

    fun getPreviousItem(current: PlayableItem): PlayableItem? {
        return if (current.isLive) {
            val channels = _liveChannels.value
            if (channels.isNotEmpty()) {
                val idx = channels.indexOfFirst { it.id == current.id }
                if (idx != -1) {
                    channels[if (idx - 1 < 0) channels.size - 1 else idx - 1]
                } else channels[0]
            } else null
        } else {
            if (mixtapes.isNotEmpty()) {
                val idx = mixtapes.indexOfFirst { it.id == current.id }
                if (idx != -1) {
                    mixtapes[if (idx - 1 < 0) mixtapes.size - 1 else idx - 1]
                } else mixtapes[0]
            } else null
        }
    }

    private fun startMetadataScheduler() {
        repoScope.launch {
            while (true) {
                val calendar = Calendar.getInstance()
                val minute = calendar.get(Calendar.MINUTE)
                val second = calendar.get(Calendar.SECOND)
                val millisecond = calendar.get(Calendar.MILLISECOND)

                val targets = listOf(5, 13, 65, 73, 125, 133)
                val nextTargetMin = targets.firstOrNull { it > minute } ?: 65
                val minutesToWait = nextTargetMin - minute

                val delayMs = (minutesToWait * 60 * 1000L) - (second * 1000L) - millisecond
                val finalDelayMs = if (delayMs > 0) delayMs else 1000L

                Log.d(TAG, "Scheduler: next target minute is $nextTargetMin (current: $minute). Sleeping for ${finalDelayMs / 1000}s.")
                delay(finalDelayMs)

                val isActivelyPlaying = _playerState.value == PlayerState.Playing || _playerState.value == PlayerState.Loading
                if (isUiInForeground || isActivelyPlaying) {
                    Log.d(TAG, "Scheduled refresh triggered via deterministic timer!")
                    refreshLiveMetadata()
                    _currentItem.value?.let { current ->
                        if (!current.isLive && !current.mixtapeAlias.isNullOrEmpty()) {
                            refreshMixtapeShowTitle(current.mixtapeAlias)
                        }
                    }
                } else {
                    Log.d(TAG, "Scheduler: skipping refresh while paused and backgrounded.")
                }
                delay(2000)
            }
        }
    }

    fun refreshCurrentAndLiveMetadata(force: Boolean = false) {
        refreshLiveMetadata(force)
        val current = _currentItem.value
        if (current != null && !current.isLive && !current.mixtapeAlias.isNullOrEmpty()) {
            refreshMixtapeShowTitle(current.mixtapeAlias, trackRefreshing = true)
        }
    }

    fun refreshLiveMetadata(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastMetadataFetchTime < METADATA_THROTTLE_MS)) {
            Log.d(TAG, "Throttling live metadata refresh.")
            return
        }

        synchronized(this) {
            if (isRefreshingLiveMetadata) {
                Log.d(TAG, "Metadata refresh already in progress.")
                return
            }
            isRefreshingLiveMetadata = true
            updateRefreshingState()
        }

        repoScope.launch {
            try {
                Log.d(TAG, "Fetching live metadata from NTS API...")
                val url = URL("https://www.nts.live/api/v2/live")
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.setRequestProperty("Accept", "application/json")

                val responseCode = connection.responseCode
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    val reader = BufferedReader(InputStreamReader(connection.inputStream))
                    val response = StringBuilder()
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        response.append(line)
                    }
                    reader.close()

                    val jsonResponse = JSONObject(response.toString())
                    val results = jsonResponse.optJSONArray("results")
                    if (results != null) {
                        val updatedChannels = _liveChannels.value.map { channel ->
                            var title = channel.title
                            var subtitle = channel.subtitle
                            var upNext = channel.upNext

                            var found = false
                            for (i in 0 until results.length()) {
                                val result = results.optJSONObject(i) ?: continue
                                val channelName = result.optString("channel_name")
                                if (channelName == channel.id.toString()) {
                                    val nowObj = result.optJSONObject("now")
                                    if (nowObj != null) {
                                        val broadcastTitle = nowObj.optString("broadcast_title")
                                        val embeds = nowObj.optJSONObject("embeds")
                                        val details = embeds?.optJSONObject("details")

                                        val showName = details?.optString("name")
                                        title = if (!showName.isNullOrEmpty()) showName
                                        else if (!broadcastTitle.isNullOrEmpty()) broadcastTitle
                                        else "NTS Radio Channel ${channel.id}"

                                        val showDesc = details?.optString("description")
                                        subtitle = if (!showDesc.isNullOrEmpty()) showDesc else "Live broadcast from NTS."
                                    }

                                    val nextObj = result.optJSONObject("next")
                                    if (nextObj != null) {
                                        val nextTitle = nextObj.optString("broadcast_title")
                                        if (!nextTitle.isNullOrEmpty()) {
                                            upNext = nextTitle
                                        }
                                    }
                                    found = true
                                    break
                                }
                            }

                            if (found) {
                                channel.copy(
                                    title = title,
                                    subtitle = subtitle,
                                    upNext = upNext
                                )
                            } else {
                                val hasRealTitle = channel.title != "NTS Radio Channel ${channel.id}" &&
                                    channel.title != "..." &&
                                    channel.title.isNotEmpty()
                                if (hasRealTitle) {
                                    channel
                                } else {
                                    channel.copy(
                                        title = "...",
                                        subtitle = "Unable to retrieve show information. Please swipe down on this card to try again.",
                                        upNext = ""
                                    )
                                }
                            }
                        }

                        _liveChannels.value = updatedChannels

                        val current = _currentItem.value
                        if (current != null && current.isLive) {
                            updatedChannels.find { it.id == current.id }?.let { updatedCurrent ->
                                _currentItem.value = updatedCurrent
                            }
                        }
                        lastMetadataFetchTime = System.currentTimeMillis()
                        Log.d(TAG, "Live metadata refreshed successfully!")
                    } else {
                        handleMetadataFetchError()
                    }
                } else {
                    Log.e(TAG, "Failed to fetch live metadata, HTTP response code: $responseCode")
                    handleMetadataFetchError()
                }
                connection.disconnect()
            } catch (e: Exception) {
                Log.e(TAG, "Error fetching live metadata", e)
                handleMetadataFetchError()
            } finally {
                synchronized(this@RadioPlaybackRepository) {
                    isRefreshingLiveMetadata = false
                    updateRefreshingState()
                }
            }
        }
    }

    private fun handleMetadataFetchError() {
        val updatedChannels = _liveChannels.value.map { channel ->
            val hasRealTitle = channel.title != "NTS Radio Channel ${channel.id}" &&
                channel.title != "..." &&
                channel.title.isNotEmpty()
            if (hasRealTitle) {
                channel
            } else {
                channel.copy(
                    title = "...",
                    subtitle = "Unable to retrieve show information. Please swipe down on this card to try again.",
                    upNext = ""
                )
            }
        }
        _liveChannels.value = updatedChannels

        val current = _currentItem.value
        if (current != null && current.isLive) {
            updatedChannels.find { it.id == current.id }?.let { updatedCurrent ->
                _currentItem.value = updatedCurrent
            }
        }
    }
}
