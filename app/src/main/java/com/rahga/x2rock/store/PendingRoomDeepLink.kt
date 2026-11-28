package com.rahga.x2rock.store

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A room asked for by a channel tile, held until the household can say which group it is.
 *
 * The id is a **player** — the room's coordinator when the tile was published — and is
 * resolved to whichever group holds that player now. A group id, from a tile published
 * before tiles were keyed by player, is accepted too while it still exists.
 */
@Singleton
class PendingRoomDeepLink @Inject constructor() {
    /**
     * A room asked for. [notice] is a line to say once the room is shown, from the screen that asked
     * for it: that screen is left behind by the navigation, and its own notice with it. [navigate]
     * false only selects the room, for when the viewer goes back to it: whether a preset takes the
     * viewer there is the Stay pin's to say, as for everything else that starts (2026-10-23).
     */
    data class Request(val roomId: String, val notice: String? = null, val navigate: Boolean = true)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    fun set(roomId: String, notice: String? = null, navigate: Boolean = true) {
        _request.value = Request(roomId, notice, navigate)
    }

    fun clear() { _request.value = null }
}
