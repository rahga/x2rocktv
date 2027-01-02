package com.rahga.x2rock.channel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.store.RoomPreferencesStore
import com.rahga.x2rock.viewmodel.sortGroups
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import javax.inject.Inject

/** A broadcast receiver gets roughly ten seconds before the system reclaims it. */
private const val BROADCAST_BUDGET_MILLIS = 8_000L

@AndroidEntryPoint
class ChannelSyncReceiver : BroadcastReceiver() {

    @Inject lateinit var household: SonosHousehold
    @Inject lateinit var channelSync: RoomsChannelSync
    @Inject lateinit var roomPrefs: RoomPreferencesStore

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TvContractCompat.ACTION_INITIALIZE_PROGRAMS) return
        val pending = goAsync()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope.launch {
            try {
                withTimeout(BROADCAST_BUDGET_MILLIS) {
                    // The app may not be running, so this connects rather than assuming a
                    // live household. connect() is a no-op if one is already up.
                    household.connect()

                    // Then *wait*. A subscription's opening snapshot arrives as an event and
                    // is applied by a collector on another dispatcher, so it is not in place
                    // the instant connect() returns — reading straight through would publish
                    // rooms with no now-playing. Both awaits return at once when the app is
                    // already running, and the enclosing timeout bounds the cold case.
                    val state = household.state.first { it.connected && it.groups.isNotEmpty() }
                    household.groupStates.first { pushed -> pushed.isNotEmpty() }

                    val tiles = state.groups.associate { it.id to household.groupState(it.id).let { s -> RoomTile(s.track?.name, s.artUrl) } }
                    // As the app publishes them: in this device's room order, without playback state.
                    channelSync.forget()
                    channelSync.sync(sortGroups(state.groups, roomPrefs.roomRanks.value).map { it.copy(playbackState = null) }, tiles)
                }
            } catch (_: TimeoutCancellationException) {
                // Out of budget. The next INITIALIZE_PROGRAMS, or the app itself, will retry.
            } catch (_: Exception) {
                // No household reachable from here — nothing to show, and no way to say so.
            } finally {
                pending.finish()
                scope.cancel()
            }
        }
    }
}
