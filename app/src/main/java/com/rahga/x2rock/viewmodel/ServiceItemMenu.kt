package com.rahga.x2rock.viewmodel

import com.rahga.x2rock.apple.AppleMusicItem
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.lan.StreamStart
import com.rahga.x2rock.smapi.Item
import com.rahga.x2rock.smapi.ItemDetails
import com.rahga.x2rock.smapi.LinkedService
import com.rahga.x2rock.smapi.ServiceContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * An item's menu — a hold or Menu on its row — and everything it can do, for the screens that list
 * a service's items: Music Services and Search. The remote's version of the Sonos app's "⋯": Play
 * now, Play next (only while the room plays from its queue, as there), Add to end of queue, Add to
 * or Remove from Sonos Favorites (T-32), then what the service itself says about the item — its artist, its album, a radio built from it, and
 * the account's favourites.
 *
 * [guard] is the screen's own, so a menu's press and a row's turn each other away alike; it marks
 * the item starting by [keyOf].
 */
class ServiceItemMenu(
    private val household: SonosHousehold,
    /** The room's group as it is now: see [RoomTarget]. */
    private val groupId: () -> String,
    private val scope: CoroutineScope,
    private val notice: TransientNotice,
    private val guard: StartGuard,
    /** What playing one item does; a list whose rows belong together plays on from it instead. */
    private val playItem: suspend (LinkedService, Item) -> StreamStart = { linked, item -> household.startServiceItem(groupId(), linked, item) },
    private val keyOf: (Target) -> String,
) {
    /** What a menu is for: a service's item, or an Apple Music search result. */
    sealed interface Target {
        val title: String
        val subtitle: String?
        val artUrl: String?
        val canQueue: Boolean

        data class Service(val linked: LinkedService, val item: Item) : Target {
            override val title get() = item.title
            override val subtitle get() = item.summary
            override val artUrl get() = item.artUrl
            override val canQueue get() = ServiceContent.canEnqueue(item, linked.service.id)
            /** A track, a station, a book to resume — or an album or playlist, played whole. */
            val canPlay get() = !ServiceContent.opens(item) || canQueue
        }

        data class Apple(val item: AppleMusicItem) : Target {
            override val title get() = item.title
            override val subtitle get() = item.artist
            override val artUrl get() = item.artworkUrl
            override val canQueue get() = true
        }
    }

    private val _open = MutableStateFlow<Target?>(null)
    val open: StateFlow<Target?> = _open.asStateFlow()

    /**
     * Whether the room plays from its queue, read as a menu opens. Play Next is offered only then,
     * as the Sonos app does: on a station there is no "next" in a queue nobody is playing.
     */
    private val _fromQueue = MutableStateFlow(false)
    val fromQueue: StateFlow<Boolean> = _fromQueue.asStateFlow()

    /** What the service says about the item — its artist, album, radio — or `null` while asked. */
    private val _details = MutableStateFlow<ItemDetails?>(null)
    val details: StateFlow<ItemDetails?> = _details.asStateFlow()
    private var detailsJob: Job? = null

    /**
     * The account's playlists a track could go in, for "Add to playlist…" — read as a menu opens on
     * one, and kept per service for the screen's life once answered: finding them is up to three
     * `getMetadata`.
     * Empty where the service has nowhere to add, which leaves the action out.
     */
    private val _playlists = MutableStateFlow<List<Item>>(emptyList())
    val playlists: StateFlow<List<Item>> = _playlists.asStateFlow()
    private val playlistsByService = mutableMapOf<String, List<Item>>()

    /**
     * The Sonos favourite the open item already is, read as a menu opens: `null` while unknown or
     * when it is none, which offers Add — a save of one already there is answered as such.
     */
    private val _sonosFavorite = MutableStateFlow<String?>(null)
    val sonosFavorite: StateFlow<String?> = _sonosFavorite.asStateFlow()
    private var sonosFavoriteJob: Job? = null

    /** The picker, while open: the track, and the playlists it can go in. */
    data class Picker(val target: Target.Service, val playlists: List<Item>)
    private val _picker = MutableStateFlow<Picker?>(null)
    val picker: StateFlow<Picker?> = _picker.asStateFlow()

    fun show(target: Target) {
        _open.value = target
        _playlists.value = emptyList()
        (target as? Target.Service)?.takeIf { !it.item.container }?.let { service ->
            val key = service.linked.key()
            playlistsByService[key]?.let { _playlists.value = it } ?: scope.launch {
                // Kept only when answered: one timeout would otherwise hide the action for the screen's life.
                val found = runCatching { household.writablePlaylists(service.linked) }.getOrNull() ?: return@launch
                playlistsByService[key] = found
                if (_open.value == target) _playlists.value = found
            }
        }
        _fromQueue.value = false
        _details.value = null
        _sonosFavorite.value = null
        sonosFavoriteJob?.cancel()
        sonosFavoriteJob = (target as? Target.Service)?.takeIf { it.canQueue }?.let { service ->
            scope.launch {
                _sonosFavorite.value = runCatching { household.favoriteFor(service.linked, service.item)?.id }.getOrNull()
            }
        }
        scope.launch {
            _fromQueue.value = runCatching { household.playingFromQueue(groupId()) }.getOrDefault(false)
        }
        detailsJob?.cancel()
        detailsJob = scope.launch {
            // A service that answers nothing more about an item still leaves Sonos's own actions;
            // an Apple result has no service of its own to ask.
            _details.value = (target as? Target.Service)
                ?.let { attempt { household.serviceItemDetails(it.linked, it.item) }.getOrNull() }
                ?: ItemDetails()
        }
    }

    fun close() {
        detailsJob?.cancel()
        sonosFavoriteJob?.cancel()
        _open.value = null
    }

    /** Play [target] now, in place of what the room plays — a track, or a whole album or playlist. */
    fun playNow(target: Target, onPlayed: () -> Unit) =
        guard.start(keyOf(target), "play ${target.title}", { started -> if (started == StreamStart.SILENT) notice.post(didNotPlay(target.title)) else onPlayed() }) {
            when (target) {
                is Target.Apple -> { household.playAppleMusic(groupId(), target.item, appleAccount()); StreamStart.PLAYING }
                is Target.Service ->
                    if (ServiceContent.opens(target.item)) household.playServiceItem(groupId(), target.linked, target.item)
                    else playItem(target.linked, target.item)
            }
        }

    /**
     * Add [target] to the queue — at its end, or with [next] after the track playing — leaving what
     * plays alone. Only what a queue can hold.
     */
    fun queue(target: Target, next: Boolean = false) {
        if (!target.canQueue) return notice.post("\"${target.title}\" isn't something a queue can hold")
        scope.launch {
            runCatching {
                when (target) {
                    is Target.Apple -> household.queueAppleMusic(groupId(), target.item, appleAccount(), next)
                    is Target.Service -> household.queueServiceItem(groupId(), target.linked, target.item, next)
                }
            }.onSuccess { notice.post(if (next) "\"${target.title}\" plays next" else "Added \"${target.title}\" to the queue") }
                .onFailure { notice.failure("add ${target.title}", it) }
        }
    }

    /** Start the radio the service builds from an item — its `relatedPlay`. */
    fun startRadio(linked: LinkedService, radio: Item, onPlayed: () -> Unit) =
        playNow(Target.Service(linked, radio), onPlayed)

    /** Add [item] to the account's favourites in its service, or take it out. */
    fun setFavorite(linked: LinkedService, item: Item, favorite: Boolean) {
        scope.launch {
            val name = linked.service.name
            runCatching { household.setServiceFavorite(linked, item, favorite) }
                .onSuccess { notice.post(if (favorite) "Added to your $name favourites" else "Removed from your $name favourites") }
                .onFailure { notice.failure(if (favorite) "add to $name favourites" else "remove from $name favourites", it) }
        }
    }

    /** Save [target] to the household's Sonos Favorites — what every controller in the house lists. */
    fun saveSonosFavorite(target: Target.Service) {
        scope.launch {
            runCatching { household.saveServiceFavorite(target.linked, target.item) }
                .onSuccess { notice.post(if (it.alreadySaved) "Already in Sonos Favorites: ${it.name}" else "Saved to Sonos Favorites: ${it.name}") }
                .onFailure { notice.failure("save ${target.title} to Sonos Favorites", it) }
        }
    }

    /** Take the Sonos favourite [favoriteId], which [target] is, out of the household's favourites. */
    fun removeSonosFavorite(target: Target.Service, favoriteId: String) {
        scope.launch {
            runCatching { household.removeFavorite(favoriteId) }
                .onSuccess { notice.post("Removed from Sonos Favorites: ${target.title}") }
                .onFailure { notice.failure("remove ${target.title} from Sonos Favorites", it) }
        }
    }

    /** Open the picker of [target]'s account's playlists; the menu closes as it does on any action. */
    fun pickPlaylist(target: Target.Service) {
        _picker.value = Picker(target, _playlists.value)
    }

    fun closePicker() { _picker.value = null }

    /** Add the track to the end of [playlist], in its service — SMAPI's `addToContainer`. */
    fun addToPlaylist(target: Target.Service, playlist: Item) {
        _picker.value = null
        scope.launch {
            runCatching { household.addToServicePlaylist(target.linked, target.item, playlist) }
                .onSuccess { notice.post("Added \"${target.item.title}\" to ${playlist.title}") }
                .onFailure { notice.failure("add ${target.item.title} to ${playlist.title}", it) }
        }
    }

    private suspend fun appleAccount(): String = household.appleMusicAccount() ?: error(NO_ACCOUNT)
}
