package com.rahga.x2rock.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rahga.x2rock.apple.AppleMusicItem
import com.rahga.x2rock.apple.ITunesSearch
import com.rahga.x2rock.lan.SonosHousehold
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/**
 * Apple Music, searched by typing or dictating, and played in the room through the household's
 * own Apple Music account. See [ITunesSearch] for why the search is Apple's public one.
 */
@HiltViewModel
class AppleMusicViewModel @Inject constructor(
    private val household: SonosHousehold,
    private val itunes: ITunesSearch,
    savedStateHandle: SavedStateHandle,
    private val shared: SharedNotice = SharedNotice(MainScope()),
) : ViewModel() {

    private val room = RoomTarget(household, savedStateHandle)

    sealed interface Results {
        data object Idle : Results
        data object Searching : Results
        data class Found(val items: List<AppleMusicItem>) : Results
        data class Failed(val message: String) : Results
    }

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _kind = MutableStateFlow(AppleMusicItem.Kind.SONG)
    val kind: StateFlow<AppleMusicItem.Kind> = _kind.asStateFlow()

    private val _results = MutableStateFlow<Results>(Results.Idle)
    val results: StateFlow<Results> = _results.asStateFlow()

    private val _notice = TransientNotice(viewModelScope)
    private val guard = StartGuard(viewModelScope, _notice, shared)
    /** The item being started, so its row can say so. */
    val starting: StateFlow<String?> = guard.starting
    val notice: StateFlow<String?> = _notice.text

    /** The storefront: the TV's own country, which is the listener's far more often than not. */
    private val country = Locale.getDefault().country.ifEmpty { "US" }

    private var searchJob: Job? = null

    fun setQuery(text: String) { _query.value = text }

    /** Songs or albums; the same words searched again, if there are any. */
    fun setKind(kind: AppleMusicItem.Kind) {
        if (_kind.value == kind) return
        _kind.value = kind
        if (_query.value.isNotBlank()) search()
    }

    fun search() {
        val term = _query.value.trim()
        if (term.isEmpty()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _results.value = Results.Searching
            _results.value = attempt { itunes.search(term, _kind.value, country) }.fold(
                // Each item once: the list is keyed by it, and a repeat would crash it.
                onSuccess = { Results.Found(it.distinctBy { item -> item.objectId }) },
                onFailure = { Results.Failed("Couldn't reach Apple's search: ${it.message ?: it}") },
            )
        }
    }

    /** Play [item] in place of the queue. Back to the room once it plays; said here if not. */
    fun play(item: AppleMusicItem, onDone: () -> Unit) {
        guard.start(item.objectId, "play ${item.title}", { onDone() }) {
            household.playAppleMusic(room.current(), item, account())
        }
    }

    /** Add [item] to the end of the queue, leaving what plays alone. */
    fun queue(item: AppleMusicItem) {
        guard.write("add ${item.title}", { "Added \"${item.title}\" to the queue" }) {
            household.queueAppleMusic(room.current(), item, account())
        }
    }

    private suspend fun account(): String = household.appleMusicAccount() ?: error(NO_ACCOUNT)
}

internal const val NO_ACCOUNT =
    "This system's Apple Music account isn't known yet: play anything from Apple Music in the Sonos app once, then try again."
