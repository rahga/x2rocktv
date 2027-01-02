package com.rahga.x2rock.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.lan.StreamStart
import com.rahga.x2rock.store.PrimaryAccounts
import com.rahga.x2rock.store.PreferredServices
import com.rahga.x2rock.smapi.Category
import com.rahga.x2rock.smapi.Item
import com.rahga.x2rock.smapi.ItemPage
import com.rahga.x2rock.smapi.LinkedService
import com.rahga.x2rock.smapi.ResumePoint
import com.rahga.x2rock.smapi.ServiceContent
import com.rahga.x2rock.smapi.Shelf
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The household's own music services — Qobuz, TIDAL, Deezer, Amazon, Saavn and the rest —
 * browsed and searched over SMAPI with the household's stored token, and played in the room
 * through its own account. Apple Music is not here: it has no usable SMAPI credential and is
 * searched through Apple's public catalogue on its own screen instead.
 *
 * A service opens on **its own library** — Deezer's Flow and Favourite Tracks, Qobuz's playlists,
 * TIDAL's collection — because on a remote browsing is the cheap path and typing the expensive
 * one. It used to open on a search field whenever the service published search categories, which
 * left every one of those libraries unreachable (compared against the Sonos app, 2026-10-08).
 * Search is a level of its own, entered from a button above the library; a service whose root is
 * empty (Sonos Radio's is, over SMAPI) opens straight onto it instead.
 *
 * Each level keeps what it showed, so Back is instant and returns to the same rows. A press on a
 * track plays it in place of the queue — inside an album or playlist, with the rest of it — a press
 * on a container opens it, and a hold opens the item's menu.
 */
@HiltViewModel
class ServiceBrowseViewModel @Inject constructor(
    private val household: SonosHousehold,
    savedStateHandle: SavedStateHandle,
    private val primaryAccounts: PrimaryAccounts,
    preferredServices: PreferredServices,
    private val appleMusic: com.rahga.x2rock.store.AppleMusicSetting,
    private val shared: SharedNotice = SharedNotice(MainScope()),
) : ViewModel() {

    private val room = RoomTarget(household, savedStateHandle)

    /** The room's group now, for the next screen to open on: never the route's own after a regroup (P-42). */
    val route: RoomRoute get() = room.forNavigation()

    /**
     * Opened from search on one container — an album, an artist — rather than on the service list:
     * the service's [LinkedService.key] and the container's id and title. Back then climbs out of
     * that container and closes, returning to the search, rather than wandering the service.
     */
    private val entry: Triple<String, String, String>? = run {
        val service = savedStateHandle.get<String>("service")?.takeIf { it.isNotEmpty() } ?: return@run null
        val container = savedStateHandle.get<String>("container")?.takeIf { it.isNotEmpty() } ?: return@run null
        Triple(service, container, savedStateHandle.get<String>("title").orEmpty())
    }

    /**
     * The Sonos favourite the entry container is, when it was opened from Browse's favourites: its
     * Play and Shuffle load the favourite itself, exactly as pressing it there always has, so
     * playing never depends on the service's browse having worked.
     */
    private val entryFavorite: String? = savedStateHandle.get<String>("favorite")?.takeIf { it.isNotEmpty() }

    /**
     * What the entry container is (`album`, `playlist`, `artist`, …), when search opened it: an
     * album or playlist found there gets Play and Shuffle at its head, as one opened from Browse
     * does. Without it the page could not tell an album from an artist, and offered neither.
     */
    private val entryKind: String? = savedStateHandle.get<String>("kind")?.takeIf { it.isNotEmpty() }

    /** What the entry container's Play and Shuffle start, if it has them. */
    private fun entryWhole(container: String, title: String): Whole? =
        entryTracks(container, title).let { tracks ->
            entryFavorite?.let { Whole.Favorite(it, tracks) } ?: tracks?.let { Whole.Container(it) }
        }

    /** The entry container as the queue takes it, where its kind is one that holds tracks. */
    private fun entryTracks(container: String, title: String): Item? =
        entryKind?.let { Item(container, title, it, null, null, container = true) }?.takeIf { ServiceContent.canEnqueue(it) }

    /**
     * Opened from search's "More from" on one service: its [LinkedService.key] and the term, so the
     * service's own search opens with every category and every page of it. Back from there returns
     * to the search it came from.
     */
    private val entrySearch: Pair<String, String>? = run {
        val service = savedStateHandle.get<String>("service")?.takeIf { it.isNotEmpty() } ?: return@run null
        val query = savedStateHandle.get<String>("query")?.takeIf { it.isNotBlank() } ?: return@run null
        service to query
    }

    sealed interface Services {
        data object Loading : Services
        data class Ready(
            val services: List<LinkedService>,
            /** Whether Apple Music is offered too: it is searched through Apple, not SMAPI, on its own screen. */
            val appleMusic: Boolean = false,
        ) : Services
        data class Failed(val message: String) : Services
    }

    sealed interface Results {
        data object Idle : Results
        data object Loading : Results
        /**
         * [total] is what the service says the whole list holds; [items] may be only its first
         * pages. [nextIndex] is how many the service has sent, repeats included — where its next
         * page starts, which the distinct [items] fall short of when it named one twice.
         * [places] is each item's 1-based place in the service's own list, repeats counted: the row a
         * queue holding the whole list has it at.
         * [moreFailed] says why the next page did not come; it is asked for again only on [retryMore].
         */
        data class Found(
            val items: List<Item>,
            val total: Int = items.size,
            val nextIndex: Int = items.size,
            val places: Map<String, Int> = emptyMap(),
            val moreFailed: String? = null,
        ) : Results {
            val hasMore: Boolean get() = items.size < total
        }
        data class Failed(val message: String) : Results
    }

    /** What a container's Play and Shuffle start: a Sonos favourite, or the container itself. */
    private sealed interface Whole {
        /** The album or playlist whose tracks it lists, for a press on one to play on from it. */
        val tracks: Item?
        data class Favorite(val id: String, override val tracks: Item?) : Whole
        data class Container(override val tracks: Item) : Whole
    }

    /**
     * One level of the trail Back climbs: a container ([id] and its [title]), or the search. Each
     * keeps its own [results], so returning to it shows the same rows without asking again.
     */
    private class Level(
        val id: String?,
        val title: String,
        val whole: Whole? = null,
    ) {
        val isSearch get() = id == null
        /** What a search's results are for; its next page asks for the same, whatever the field says by then. */
        var searched: Pair<Category, String>? = null
        var results: Results = Results.Idle
        /** The row last opened from this level, for Back to land on rather than the first. */
        var opened: String? = null
        /** The audiobook this level lists the chapters of, and where its service has it resumed. */
        var book: Item? = null
        var resume: ResumePoint? = null
    }

    private val _services = MutableStateFlow<Services>(Services.Loading)
    val services: StateFlow<Services> = _services.asStateFlow()

    /** The service being used, or `null` while its list is showing. */
    private val _active = MutableStateFlow<LinkedService?>(null)
    val active: StateFlow<LinkedService?> = _active.asStateFlow()

    private val _categories = MutableStateFlow<List<Category>>(emptyList())
    val categories: StateFlow<List<Category>> = _categories.asStateFlow()

    private val _category = MutableStateFlow<Category?>(null)
    val category: StateFlow<Category?> = _category.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _results = MutableStateFlow<Results>(Results.Idle)
    val results: StateFlow<Results> = _results.asStateFlow()

    /** Whether the search level is the one showing — the field and categories, rather than a library. */
    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    /** The container showing, under the service's own name: what the screen says it is in. */
    private val _place = MutableStateFlow<String?>(null)
    val place: StateFlow<String?> = _place.asStateFlow()

    /** The id of the container showing, so a menu does not offer to open the place it is in. */
    private val _here = MutableStateFlow<String?>(null)
    val here: StateFlow<String?> = _here.asStateFlow()

    /** The row focus belongs on when a level is shown again: the one that was opened from it. */
    private val _returnTo = MutableStateFlow<String?>(null)
    val returnTo: StateFlow<String?> = _returnTo.asStateFlow()

    /** Where the book showing resumes, so its chapter row can say so; null for anything else. */
    private val _resume = MutableStateFlow<ResumePoint?>(null)
    val resume: StateFlow<ResumePoint?> = _resume.asStateFlow()

    /** Whether the container showing can be played whole — an album, a playlist, a favourite. */
    private val _playsWhole = MutableStateFlow(false)
    val playsWhole: StateFlow<Boolean> = _playsWhole.asStateFlow()

    /**
     * Whether the level showing is an album, whose tracks are drawn with their numbers as the Sonos
     * app draws them (Plex, 2026-10-12). Nowhere else: a playlist's tracks carry their albums' numbers.
     */
    private val _numbered = MutableStateFlow(false)
    val numbered: StateFlow<Boolean> = _numbered.asStateFlow()

    private val _notice = TransientNotice(viewModelScope)
    private val guard = StartGuard(viewModelScope, _notice, shared)
    /** The item being started — or [WHOLE] — so its row can say so. */
    val starting: StateFlow<String?> = guard.starting
    val notice: StateFlow<String?> = _notice.text

    private val _reach = MutableStateFlow(ServiceReach())
    /** What the list names below its services: see [ServiceReach]. */
    val reach: StateFlow<ServiceReach> = _reach.asStateFlow()

    private val trail = ArrayDeque<Level>()

    /** The service's own page, where it publishes one — see [SonosHousehold.serviceShelves]. */
    private var shelves: List<Shelf> = emptyList()
    private var job: Job? = null
    private var moreJob: Job? = null

    init {
        viewModelScope.launch {
            // Side by side: the Apple answer is a speaker round trip neither the list nor an entry
            // container needs to wait for.
            val apple = async { attempt { appleMusic.shown() }.getOrDefault(false) }
            val services = attempt { household.searchableServices() }
            entry?.let { (key, container, title) ->
                services.getOrNull()?.firstOrNull { it.key() == key }?.let { service ->
                    _active.value = service
                    browse(container, title, entryWhole(container, title))
                }
            }
            if (entry == null) entrySearch?.let { (key, query) ->
                services.getOrNull()?.firstOrNull { it.key() == key }?.let { service ->
                    _active.value = service
                    _categories.value = attempt { household.serviceCategories(service) }.getOrDefault(emptyList())
                    _category.value = _categories.value.firstOrNull()
                    _query.value = query
                    search()
                }
            }
            _services.value = services.fold(
                onSuccess = { Services.Ready(it, apple.await()) },
                onFailure = { Services.Failed("Couldn't read this system's services: ${it.message ?: it}") },
            )
            // Drawn only under the services list, which an entry's Back leaves rather than shows: its
            // reads are a favourites and a history round trip each, saved where it never appears. An
            // entry whose service is not listed opens on the list after all, and there it is wanted.
            if (services.isSuccess && _active.value == null) _reach.value = serviceReach(household, appleMusic)
        }
    }

    /**
     * Open a service on its library, learning its search categories alongside. A root that comes
     * back empty, from a service that can be searched, gives way to the search: Sonos Radio answers
     * its SMAPI root with nothing at all. A *refused* root says so, with the search one press up:
     * falling to the search hid the refusal, and a lapsed Saavn account opened on a keyboard whose
     * every search failed the same way (P-96, 2026-10-23).
     */
    fun open(service: LinkedService) {
        _active.value = service
        _query.value = ""
        _categories.value = emptyList()
        _category.value = null
        trail.clear()
        shelves = emptyList()
        job?.cancel()
        moreJob?.cancel()
        val root = Level("root", service.service.name).also { trail.addLast(it) }
        show(root)
        publish(root, Results.Loading)
        job = viewModelScope.launch {
            val cats = async { attempt { household.serviceCategories(service) }.getOrDefault(emptyList()) }
            // The service's own page, where its manifest names one: what the Sonos app opens it on —
            // Sonos Radio's shelves, Spotify's and Deezer's personal ones. Asked beside the root.
            val page = async { attempt { household.browseService(service, "root") } }
            val ownPage = async { attempt { household.serviceShelves(service) }.getOrDefault(emptyList()) }
            _categories.value = cats.await()
            _category.value = _categories.value.firstOrNull()
            shelves = ownPage.await()
            val answered = page.await()
            val rootItems = answered.getOrNull()?.items.orEmpty()
            if (shelves.isNotEmpty()) {
                // The shelves first, then the root's own rows, so nothing the root reached is lost:
                // Spotify's page holds no "Your Music" that opens (2026-10-11). A row a shelf already
                // names is left out: TuneIn's page and root both carry Music, News & Talk and Sports,
                // under different ids (2026-10-12). By title, as a listener tells them apart.
                publish(root, Results.Found(shelves.mapIndexed { i, shelf ->
                    Item("$SHELF$i", shelf.title, "container", shelfCount(shelf.items), shelf.items.first().artUrl, container = true)
                } + rootItems.filterNot { r -> shelves.any { it.title.trim().equals(r.title.trim(), ignoreCase = true) } }))
                return@launch
            }
            if (answered.isSuccess && rootItems.isEmpty() && _categories.value.isNotEmpty()) {
                trail.clear()
                show(Level(null, service.service.name).also { trail.addLast(it) })
                return@launch
            }
            publish(root, answered.fold(
                onSuccess = { found(it) },
                onFailure = { Results.Failed("${service.service.name} wouldn't open: ${it.message ?: it}") },
            ))
        }
    }

    /** Step into the search, above whatever library level is showing. */
    fun openSearch() {
        if (_active.value == null || _categories.value.isEmpty() || trail.lastOrNull()?.isSearch == true) return
        job?.cancel()
        moreJob?.cancel()
        show(Level(null, "Search").also { trail.addLast(it) })
    }

    fun setCategory(category: Category) {
        if (_category.value == category) return
        _category.value = category
        if (_query.value.isNotBlank()) search()
    }

    fun setQuery(text: String) { _query.value = text }

    fun search() {
        val service = _active.value ?: return
        val category = _category.value ?: return
        val term = _query.value.trim().ifEmpty { return }
        // Whatever was opened from an earlier search is behind this one now.
        while (trail.isNotEmpty() && trail.last().isSearch.not() && trail.any { it.isSearch }) trail.removeLast()
        if (trail.lastOrNull()?.isSearch != true) trail.addLast(Level(null, "Search"))
        val level = trail.last()
        level.searched = category to term
        show(level)
        job?.cancel()
        moreJob?.cancel()
        job = viewModelScope.launch {
            publish(level, Results.Loading)
            publish(level, attempt { household.searchService(service, category, term) }.fold(
                onSuccess = { found(it) },
                onFailure = { Results.Failed("${service.service.name} wouldn't answer: ${it.message ?: it}") },
            ))
        }
    }

    /** Open a container. [title] is what names it in the trail Back follows back out. */
    fun browse(id: String, title: String) = browse(id, title, null)

    private fun browse(id: String, title: String, whole: Whole?) {
        val service = _active.value ?: return
        val level = Level(id, title, whole).also { trail.addLast(it) }
        // A shelf's stations came with the page: nothing to ask for.
        shelves.getOrNull(id.removePrefix(SHELF).toIntOrNull()?.takeIf { id.startsWith(SHELF) } ?: -1)?.let { shelf ->
            show(level)
            publish(level, Results.Found(shelf.items))
            return
        }
        show(level)
        job?.cancel()
        moreJob?.cancel()
        job = viewModelScope.launch {
            publish(level, Results.Loading)
            publish(level, attempt { household.browseService(service, id) }.fold(
                onSuccess = { found(it) },
                onFailure = { Results.Failed("${service.service.name} wouldn't open ${title}: ${it.message ?: it}") },
            ))
        }
    }

    /**
     * Fetch the next page of what is showing, once the list nears its end. A service answers 100
     * at a time; a playlist of 300 used to stop at the hundredth row with nothing to say so.
     *
     * A page that fails stays failed until [retryMore]: the list asks for more as rows compose, and
     * asking again from there would hammer a service that is down (P-49).
     */
    fun loadMore() {
        val shown = (trail.lastOrNull()?.results as? Results.Found) ?: return
        if (shown.moreFailed == null) fetchMore()
    }

    /** The footer's Try again, after the next page failed. */
    fun retryMore() = fetchMore()

    private fun fetchMore() {
        val service = _active.value ?: return
        val level = trail.lastOrNull() ?: return
        val shown = level.results as? Results.Found ?: return
        if (!shown.hasMore || moreJob?.isActive == true) return
        if (shown.moreFailed != null) publish(level, shown.copy(moreFailed = null))
        moreJob = viewModelScope.launch {
            val next = attempt {
                if (level.isSearch) {
                    val (category, term) = level.searched ?: return@launch
                    household.searchService(service, category, term, index = shown.nextIndex)
                } else {
                    household.browseService(service, level.id!!, index = shown.nextIndex)
                }
            }.getOrElse {
                publish(level, shown.copy(moreFailed = it.message ?: it.toString()))
                return@launch
            }
            // A service that answers an empty page past where it said the list ended has no more,
            // whatever its total claimed; believing the total would ask again on every frame.
            val total = if (next.items.isEmpty()) shown.items.size else shown.total
            publish(level, found(shown.items + next.items, total, sent = shown.nextIndex + next.items.size,
                places = placesOf(next.items, after = shown.nextIndex) + shown.places))
        }
    }

    /** Each service's primary account on this device; see [PrimaryAccounts]. */
    val primaries: StateFlow<Map<String, String>> = primaryAccounts.primaries

    /** This device's preferred services, which lead the list in their order. */
    val preferred: StateFlow<List<String>> = preferredServices.order

    /** The service row whose hold menu is open — "Make primary" — or `null`. */
    private val _serviceMenu = MutableStateFlow<LinkedService?>(null)
    val serviceMenu: StateFlow<LinkedService?> = _serviceMenu.asStateFlow()

    /** A hold on a service row: its menu, where it has another account to be primary over. */
    fun openServiceMenu(linked: LinkedService) {
        val all = (_services.value as? Services.Ready)?.services.orEmpty()
        if (all.count { it.service.id == linked.service.id } > 1) _serviceMenu.value = linked
    }

    fun closeServiceMenu() { _serviceMenu.value = null }

    fun makePrimary(linked: LinkedService) {
        primaryAccounts.makePrimary(linked)
        _notice.post("${linked.nickname.ifEmpty { linked.service.name }} is now ${linked.service.name}'s primary account here")
    }

    /** The menu a hold or Menu on a row opens. */
    val menu = ServiceItemMenu(household, room::current, viewModelScope, _notice, guard, ::start) {
        (it as ServiceItemMenu.Target.Service).item.id
    }

    /** Open a hold's menu on [item], from the service showing. */
    fun openMenu(item: Item) {
        val service = _active.value ?: return
        menu.show(ServiceItemMenu.Target.Service(service, item))
    }

    /** Open [id] as a level of its own — an artist or album named by an item's menu. */
    fun openRelated(id: String, title: String, album: Boolean = false) {
        if (trail.lastOrNull()?.id == id) return
        (menu.open.value as? ServiceItemMenu.Target.Service)?.let { trail.lastOrNull()?.opened = it.item.id }
        browse(id, title, if (album) Whole.Container(Item(id, title, "album", null, null, container = true)) else null)
    }

    /**
     * A book's chapters, as a level of their own: the book is a container of them, listed as
     * ordinary tracks (Audible, x2rock 2026-10-06). Its place is read first, so the list opens on
     * the chapter it is in, marked; pressing the book itself still resumes it.
     */
    fun openChapters(book: Item) {
        val service = _active.value ?: return
        val from = trail.lastOrNull() ?: return
        from.opened = book.id
        viewModelScope.launch {
            val resume = attempt { household.bookResume(service, book) }.getOrNull()
            // Back, a second press, or anything opened while the place was read has moved on from
            // where this was asked: the chapters would land on top of whatever shows now.
            if (trail.lastOrNull() !== from) return@launch
            browse(book.id, book.title, null)
            trail.lastOrNull()?.takeIf { it.id == book.id }?.let { level ->
                level.book = book
                level.resume = resume
                level.opened = resume?.id
                show(level)
            }
        }
    }

    /**
     * Play the container showing from its start, or with [shuffle] on — the Sonos app's Play and
     * Shuffle at the head of an album. Shuffle is set first, so the load starts shuffled; Play
     * leaves the room's shuffle as it was.
     */
    fun playWhole(shuffle: Boolean, onPlayed: () -> Unit) {
        val whole = trail.lastOrNull()?.whole ?: return
        val service = _active.value ?: return
        guard.start(WHOLE, "play ${trail.lastOrNull()?.title}", { onPlayed() }) {
            val groupId = room.current()
            if (shuffle) household.setShuffle(groupId, true)
            when (whole) {
                is Whole.Favorite -> household.loadFavorite(groupId, whole.id)
                is Whole.Container -> household.playServiceItem(groupId, service, whole.tracks)
            }
        }
    }

    /**
     * What a press does: resume an audiobook where it was left off, open any other container, or
     * play a leaf in place of the queue. An audiobook is a container of chapters, but what a
     * listener wants on pressing it is to carry on, not to pick a chapter — see
     * [ServiceContent.isResumable].
     */
    fun select(item: Item, onPlayed: () -> Unit) {
        // In a book's chapters, the chapter its place is in carries on from there; any other plays
        // from its start, which is what picking a chapter asks for.
        trail.lastOrNull()?.takeIf { it.resume?.id == item.id }?.book?.let { book ->
            val service = _active.value ?: return
            guard.start(item.id, "resume ${book.title}", { onPlayed() }) {
                household.startServiceItem(room.current(), service, book)
            }
            return
        }
        if (ServiceContent.opens(item)) {
            trail.lastOrNull()?.opened = item.id
            browse(item.id, item.title, if (ServiceContent.canEnqueue(item)) Whole.Container(item) else null)
            return
        }
        val service = _active.value ?: return
        guard.startStream(item.id, "play ${item.title}", didNotPlay(item.title), onPlayed) {
            start(service, item)
        }
    }

    /**
     * Start [item]: a track in an album or playlist showing plays on into the rest of it (P-140), and
     * anything else — a search's track, a station, a chapter — plays by itself.
     */
    private suspend fun start(service: LinkedService, item: Item): StreamStart {
        val level = trail.lastOrNull()
        val container = level?.whole?.tracks
        val place = (level?.results as? Results.Found)?.places?.get(item.id)
        return if (container != null && place != null) household.playFromContainer(room.current(), service, container, item, place)
        else household.startServiceItem(room.current(), service, item)
    }

    /**
     * Back's effect: climb out one level at a time — a container, the search — then back to the
     * service list, and only past that does the screen close. Returns true when it handled Back.
     */
    fun back(): Boolean {
        // Entered from search, on a container or on this service's own search: its top is where
        // Back leaves, back to the search it came from.
        if ((entry != null || entrySearch != null) && trail.size <= 1) return false
        if (trail.size > 1) {
            job?.cancel()
            moreJob?.cancel()
            trail.removeLast()
            show(trail.last())
            return true
        }
        if (_active.value != null) {
            job?.cancel()
            moreJob?.cancel()
            trail.clear()
            _active.value = null
            _results.value = Results.Idle
            _searching.value = false
            _place.value = null
            _categories.value = emptyList()
            return true
        }
        return false
    }

    /** Make [level] the one showing, with whatever it last held. */
    private fun show(level: Level) {
        _searching.value = level.isSearch
        // A service's root is named by the header already; anything deeper, or a container entered
        // straight from Browse or Search, says what it is.
        _place.value = level.title.takeIf { !level.isSearch && (trail.size > 1 || entry != null) }
        _returnTo.value = level.opened
        _here.value = level.id
        _playsWhole.value = playsWhole(level)
        _numbered.value = level.whole?.tracks?.itemType.equals("album", ignoreCase = true)
        _resume.value = level.resume
        _results.value = level.results
    }

    /** Record [results] on [level], and show them if it is still the level showing. */
    private fun publish(level: Level, results: Results) {
        level.results = results
        if (trail.lastOrNull() === level) {
            // Play's offer first: whoever sees the results must not still see Play on an empty one.
            _playsWhole.value = playsWhole(level)
            _results.value = results
        }
    }

    /**
     * Whether [level] offers Play and Shuffle: an album or playlist, unless it turned out to hold
     * nothing. SoundCloud lists its albums `canPlay` and answers each one's contents with none, and
     * the Sonos app's page for one has no tracks and no Play (P-23, 2026-10-12); played anyway, it
     * loaded and never started. Nor one that would not open: a lapsed Saavn album offered both under
     * its refusal (P-98, 2026-10-23). While it loads it offers them, so the row does not jump.
     */
    private fun playsWhole(level: Level) = level.whole != null && when (val r = level.results) {
        is Results.Found -> r.items.isNotEmpty()
        is Results.Failed -> false
        else -> true
    }
}

/** The id a shelf of a service's page is listed under; never a service's own id. */
private const val SHELF = "\u0000shelf:"

/**
 * A shelf's count as what it holds: stations; or — Browse Radio's Music, News & Talk, Sports and
 * Locations — places to open, which read "4 stations" until 2026-10-11; or, for Spotify's and
 * Deezer's albums and playlists, items.
 */
internal fun shelfCount(items: List<Item>): String {
    val n = items.size
    fun count(one: String, many: String) = if (n == 1) "1 $one" else "$n $many"
    return when {
        items.all { it.itemType == "program" || it.itemType == "stream" } -> count("station", "stations")
        items.all { it.container && it.itemType == "container" } -> count("category", "categories")
        else -> count("item", "items")
    }
}

/** What [ServiceBrowseViewModel.starting] holds while a container plays whole: no row is starting. */
const val WHOLE = "\u0000whole"

/**
 * A page of a service's items for the list, each id once. The list is keyed by id, and a service
 * that names one item twice — radio directories and service browse trees both do — would otherwise
 * throw "Key was already used" and take the app down. The first occurrence is kept.
 */
private fun found(page: ItemPage) = found(page.items, page.total, sent = page.items.size, places = placesOf(page.items))

/** Each of [items]' 1-based place in the list they are the next page of, [after] the rows before; a repeat's is its first. */
private fun placesOf(items: List<Item>, after: Int = 0): Map<String, Int> =
    items.withIndex().reversed().associate { (i, item) -> item.id to after + i + 1 }

private fun found(items: List<Item>, total: Int, sent: Int, places: Map<String, Int>): ServiceBrowseViewModel.Results.Found {
    val unique = items.distinctBy { it.id }
    // Duplicates dropped make the list shorter than the service counted; the shortfall is not more
    // to fetch, so the total moves down with it.
    return ServiceBrowseViewModel.Results.Found(unique, (total - (items.size - unique.size)).coerceAtLeast(unique.size), nextIndex = sent, places = places)
}

/** A stable key for a linked service: the service, plus the account so two accounts of one are distinct. */
fun LinkedService.key(): String = "${service.id}:${accountId ?: "anon"}"
