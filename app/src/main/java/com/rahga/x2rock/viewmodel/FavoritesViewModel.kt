package com.rahga.x2rock.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rahga.x2rock.model.Favorite
import com.rahga.x2rock.model.Playlist
import com.rahga.x2rock.model.HistoryItem
import com.rahga.x2rock.lan.SonosCommandException
import com.rahga.x2rock.lan.SonosHousehold
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.rahga.x2rock.store.PendingRoomDeepLink
import com.rahga.x2rock.store.Preset
import com.rahga.x2rock.store.PresetStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import javax.inject.Inject

@HiltViewModel
class FavoritesViewModel @Inject constructor(
    private val household: SonosHousehold,
    savedStateHandle: SavedStateHandle,
    private val presetStore: PresetStore,
    private val roomLink: PendingRoomDeepLink,
    /** The application's: a preset outlives this screen (P-70). */
    private val appScope: CoroutineScope = MainScope(),
    private val shared: SharedNotice = SharedNotice(appScope),
) : ViewModel() {

    /** The room this screen plays into; the Radio screen is opened on the same one. */
    private val room = RoomTarget(household, savedStateHandle)

    /** The room's current group, for the screens opened from here; see [RoomTarget]. */
    val route: RoomRoute get() = room.forNavigation()

    sealed interface UiState {
        data object Loading : UiState
        data class Success(
            val items: List<Favorite>,
            val activeId: String?,
            /** The household's Sonos playlists, listed after the favourites as the Sonos app does. */
            val playlists: List<Playlist> = emptyList(),
            /** What the household played lately, newest first. */
            val recent: List<HistoryItem> = emptyList(),
            /** Why there is no recently played list, when the household said: history is off. */
            val recentNote: String? = null,
            /** What [activeId]'s row says: "Now playing" or "Paused" ([favoriteMark]). */
            val activeLabel: String? = null,
        ) : UiState
        data class Error(val message: String) : UiState
    }

    private val _uiState = MutableStateFlow<UiState>(UiState.Loading)
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _notice = TransientNotice(viewModelScope)
    private val guard = StartGuard(viewModelScope, _notice)
    /** What is being started — a favourite's id, or a [playlistKey], [recentKey] or [presetKey]. */
    val loadingFavoriteId: StateFlow<String?> = guard.starting

    /** Why the last favourite did not load, for a few seconds. */
    val notice: StateFlow<String?> = _notice.text

    /** The services this household can browse here, by [com.rahga.x2rock.smapi.LinkedService.key]. */
    private val _browsable = MutableStateFlow<Set<String>>(emptySet())
    val browsable: StateFlow<Set<String>> = _browsable.asStateFlow()

    init {
        load()
        viewModelScope.launch {
            _browsable.value = runCatching { household.searchableServices() }.getOrDefault(emptyList()).map { it.key() }.toSet()
        }
    }


    /** This device's presets, newest last: see [Preset]. */
    val presets: StateFlow<List<Preset>> = presetStore.presets

    private val _deleteArmed = MutableStateFlow<String?>(null)

    /**
     * What a second Menu press would remove — a preset ([presetKey]) or a Sonos favourite
     * ([favoriteKey]) — if the first was just made.
     */
    val deleteArmed: StateFlow<String?> = _deleteArmed.asStateFlow()

    /**
     * Bring [preset] back: set each speaker's level, gather the rooms, then start its favourite.
     * Levels come **first**, before the regroup, so nothing starts loud: a speaker's level is its
     * own and survives a join, and a room joining a group plays the group's music at once — at
     * whatever level it was left on, had that not already been set. The room it now forms, which
     * may not be the one Browse was opened from, becomes the selected room; whether the viewer is
     * taken there is the Stay pin's to say, as for everything else that starts (owner, 2026-10-23).
     *
     * Run in the application's scope, not this screen's: Back while it was "Starting…" cancelled it
     * wherever it stood — levels set and nothing grouped, a room pulled from its group and the rest
     * never joined, or the rooms grouped without the favourite — and said nothing, a cancellation
     * being nothing to say (P-70, 2026-10-23). Now it finishes, and says how it went on the shared
     * line, which the room's pane draws, once the screen that started it has gone.
     */
    fun applyPreset(preset: Preset, onDone: () -> Unit) {
        val what = "start ${preset.name}"
        startOne(presetKey(preset.id), what, onDone) {
            val formed = appScope.async {
                try {
                    bringBack(preset)
                } catch (e: Throwable) {
                    // While this screen lives its own guard says it, where the viewer is.
                    // Once it has gone (its scope cancelled), a preset still running says its own.
                    if (!viewModelScope.isActive) shared.failure(what, e)
                    throw e
                }
            }.await()
            // And this screen's own presses go there too, as its header and the shared player now
            // do: with the pin held the viewer is still here, and the next favourite pressed is
            // for the room just started, not the one Browse was opened from (P-100).
            room.choose(formed)
        }
    }

    /** Brings [preset] back; answers a player of the room it formed. */
    private suspend fun bringBack(preset: Preset): String {
        // All at once, each to its own speaker. One whose level could not be set stays out, as does
        // an adjustable one the preset holds no level for: either would play at once at whatever
        // level it was left on (P-40). A fixed line-out is the amplifier's and always comes.
        // A speaker bonded into a room since the preset was saved stands as that room (issue #2).
        val (playerIds, volumes) = household.asRoomsNow(preset.playerIds, preset.volumes)
        val failed = household.setLevelsBeforeJoining(volumes)
        val fixed = household.playerVolumes.value.filterValues { it.fixed }.keys
        val leftOut = playerIds.filter { it in failed || (it !in volumes && it !in fixed) }
        val joining = playerIds - leftOut.toSet()
        val names = leftOut.joinToString { household.playerName(it) }
        if (joining.isEmpty()) error("couldn't set the volume in $names")
        val groupId = household.gatherRooms(joining)
        preset.favoriteId?.let { household.loadFavorite(groupId, it) }
        // Said on the shared line, which every screen draws: this screen may be left behind, by the
        // pin's return to the room or by Back while this ran.
        roomLink.set(
            joining.first(),
            notice = "Left out $names: couldn't set its volume".takeIf { leftOut.isNotEmpty() },
            navigate = false,
        )
        return joining.first()
    }

    /**
     * Two presses of Menu, as the queue's Clear is two: the first arms and says so, the second
     * deletes. A preset is only this device's, so deleting one touches nothing on the speakers.
     */
    fun deletePreset(preset: Preset) {
        if (!armed(presetKey(preset.id), "Hold again to delete \"${preset.name}\"")) return
        presetStore.remove(preset.id)
        _notice.post("Deleted \"${preset.name}\"")
    }

    /**
     * Take [favorite] out of the household's Sonos Favorites, on the second of two presses as a
     * preset is deleted: it is every controller's list, not this device's.
     */
    fun removeFavorite(favorite: Favorite) {
        if (!armed(favoriteKey(favorite.id), "Hold again to remove \"${favorite.name}\" from Sonos Favorites")) return
        viewModelScope.launch {
            runCatching { household.removeFavorite(favorite.id) }
                .onSuccess {
                    // A [refresh] in flight may have read the list before this, and would put the row back.
                    loadJob?.cancel()
                    // Dropped in place rather than read again: a reload empties the list, and focus with it.
                    (_uiState.value as? UiState.Success)?.let { s -> _uiState.value = s.copy(items = s.items.filterNot { it.id == favorite.id }) }
                    _notice.post("Removed \"${favorite.name}\" from Sonos Favorites")
                }
                .onFailure { _notice.failure("remove ${favorite.name}", it) }
        }
    }

    /** Whether [key] was armed by the press before this one; if not, arm it with [prompt]. */
    private fun armed(key: String, prompt: String): Boolean {
        disarm?.cancel()
        if (_deleteArmed.value == key) {
            _deleteArmed.value = null
            return true
        }
        _deleteArmed.value = key
        _notice.post(prompt)
        // One disarm at a time: an older press's timer would otherwise disarm a newer arming early.
        disarm = viewModelScope.launch {
            delay(DELETE_ARM_MILLIS)
            _deleteArmed.value = null
        }
        return false
    }
    private var disarm: Job? = null

    fun reload() = load()

    /**
     * Read the lists again under what is shown, for a return to this screen: it waits behind the
     * service pages opened from it, and a favourite saved there was missing until Browse was left and
     * opened again (P-141). Nothing is emptied first, so focus stays on its row; a read that fails
     * leaves the lists as they were.
     */
    fun refresh() {
        if (_uiState.value !is UiState.Success) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch { attempt { read() }.onSuccess { _uiState.value = it } }
    }

    fun loadFavorite(favoriteId: String, onDone: () -> Unit) =
        startOne(favoriteId, "play that favourite", onDone) { household.loadFavorite(room.current(), favoriteId) }

    /** Play a Sonos playlist in place of the queue, the same way a favourite is played. */
    fun loadPlaylist(playlistId: String, onDone: () -> Unit) =
        startOne(playlistKey(playlistId), "play that playlist", onDone) { household.loadPlaylist(room.current(), playlistId) }

    /** Play something from recently played again. See `SonosHousehold.replay`. */
    fun replay(item: HistoryItem, onDone: () -> Unit) =
        startOne(recentKey(item), "play ${item.name}", onDone) { household.replay(room.current(), item) }

    /** Add a playlist to the end of the queue, leaving what plays alone. */
    fun appendPlaylist(playlist: Playlist) {
        viewModelScope.launch {
            runCatching { household.appendPlaylist(room.current(), playlist.id) }
                .onSuccess { _notice.post("Added \"${playlist.name}\" to the queue") }
                .onFailure { _notice.failure("add that playlist", it) }
        }
    }

    private fun startOne(key: String, what: String, onDone: () -> Unit, block: suspend () -> Unit) =
        guard.start(key, what, { onDone() }, block)

    /**
     * The read in flight, cancelled by the next: [reload] used to start a second read beside the one
     * from opening, and whichever landed last won — the opening read could overwrite the reload's
     * "Recently played is off" (P-99, 2026-10-23).
     */
    private var loadJob: Job? = null

    private fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.value = UiState.Loading
            // Not `runCatching`: a read cancelled by the next must not publish its cancellation as an error.
            attempt { read() }
                .onSuccess { _uiState.value = it }
                .onFailure { _uiState.value = UiState.Error(it.message ?: "Failed to load favorites") }
        }
    }

    private suspend fun read(): UiState.Success {
        // Hidden, not greyed: a favourite whose service was removed cannot be played,
        // and only the Sonos app can delete or re-add it, so a row for it would be one
        // with nothing behind it. Re-add the service and they return by themselves.
        // Three reads of the household, none depending on another, so they go out
        // together: the screen waits for the slowest rather than the sum.
        val (favs, playlists, history) = coroutineScope {
            val favs = async { household.favorites().let { it.copy(items = it.items.filter { f -> f.playable }) } }
            // Its own read, and allowed to fail on its own: no playlists must not mean
            // no favourites.
            val playlists = async { runCatching { household.playlists().playlists }.getOrDefault(emptyList()) }
            // Also its own read. With the Sonos app's Personalization off, the household
            // refuses it with ERROR_DISALLOWED_BY_POLICY — said, rather than an empty list.
            val history = async { runCatching { household.history() } }
            Triple(favs.await(), playlists.await(), history.await())
        }
        // What is playing comes from the subscription, so only the list is fetched.
        val group = household.groupState(room.forNavigation().groupId)
        val activeLabel = favoriteMark(group.playbackState)
        val activeId = activeLabel?.let { group.container?.name?.let { playingFavorite(favs.items, it)?.id } }
        // Not de-duplicated by name: two "The Main Mix" in the office history are two
        // different Radio Paradise streams, with different ids.
        val recent = history.getOrDefault(emptyList()).filter { it.playable }
        val recentNote = (history.exceptionOrNull() as? SonosCommandException)
            ?.takeIf { it.detail.startsWith("ERROR_DISALLOWED_BY_POLICY") }
            ?.let { HISTORY_OFF }
        return UiState.Success(favs.items, activeId, playlists, recent, recentNote, activeLabel)
    }
}

/**
 * What [FavoritesViewModel.loadingFavoriteId] holds while a playlist loads. Favourite and
 * playlist ids are separate number spaces — both can be "6" — so one is marked.
 */
fun playlistKey(playlistId: String) = "playlist:$playlistId"

/**
 * The mark on the favourite the room has loaded, by what the room is doing ([roomActivity]): "Now
 * playing" while it plays, "Paused" while paused, and none once stopped. A lapsed Saavn playlist,
 * stopped and unable to play, was marked "Now playing" (P-98, 2026-10-23).
 */
fun favoriteMark(playbackState: String?): String? = when (roomActivity(playbackState, hasSource = true)) {
    RoomActivity.PLAYING -> "Now playing"
    RoomActivity.PAUSED -> RoomActivity.PAUSED.label
    else -> null
}

/**
 * The favourite a room is playing, found by its container's name — the only link the player gives
 * from what plays back to a favourite. Browse marks it, and a preset saved from the room keeps it.
 */
fun playingFavorite(favorites: List<Favorite>, containerName: String): Favorite? =
    favorites.firstOrNull { it.playable && it.name == containerName }

/** [FavoritesViewModel.loadingFavoriteId] while a recently played item loads. */
fun recentKey(item: HistoryItem) = "recent:${item.id.serviceId}:${item.id.objectId}"

/** [FavoritesViewModel.loadingFavoriteId] while a preset is being brought back. */
fun presetKey(id: String) = "preset:$id"
fun favoriteKey(id: String) = "favorite:$id"

private const val DELETE_ARM_MILLIS = 4_000L

internal const val HISTORY_OFF =
    "Recently played is off: Personalization is turned off for this system in the Sonos app."
