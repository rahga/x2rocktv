package com.rahga.x2rock.ui.screens

import com.rahga.x2rock.ui.theme.requestFocusSafely
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.rahga.x2rock.ui.components.SearchField
import com.rahga.x2rock.ui.theme.requestFocusRetrying
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.rahga.x2rock.radio.Station
import com.rahga.x2rock.ui.components.DotScanner
import com.rahga.x2rock.ui.components.NoticeBanner
import com.rahga.x2rock.ui.components.MediaRow
import com.rahga.x2rock.ui.components.RowStatus
import com.rahga.x2rock.ui.components.ScreenHeader
import com.rahga.x2rock.ui.theme.AppButton
import com.rahga.x2rock.viewmodel.AfterPlayingViewModel
import com.rahga.x2rock.viewmodel.PlayerViewModel
import com.rahga.x2rock.viewmodel.RadioViewModel

/**
 * The radio directory: categories down the left, their stations on the right. A category is
 * chosen with a press rather than on focus, so moving down the list does not send a request
 * to a third party for every row passed.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RadioScreen(
    room: String,
    onBack: () -> Unit,
    /** The activity's: its bar says what the room now plays, as Browse's does. */
    playerViewModel: PlayerViewModel,
    /** A station started: back to the room, or not, as the header's [StayPin] says. */
    onPlayed: () -> Unit,
    viewModel: RadioViewModel = hiltViewModel(),
    afterPlaying: AfterPlayingViewModel = hiltViewModel(),
) {
    val playerState by playerViewModel.uiState.collectAsState()
    val selected by viewModel.selected.collectAsState()
    val stations by viewModel.stations.collectAsState()
    val starting by viewModel.starting.collectAsState()
    val notice by viewModel.notice.collectAsState()
    val byUrl by viewModel.byUrl.collectAsState()
    var address by rememberSaveable { mutableStateOf("") }
    val addressFocus = remember { FocusRequester() }
    // The field takes focus as it opens, which brings the keyboard up: opening it is asking to type.
    LaunchedEffect(byUrl) { if (byUrl) addressFocus.requestFocusRetrying(evenOnTouch = true) }
    val firstFocus = remember { FocusRequester() }
    BackHandler { onBack() }
    // Retried: the first category is a lazy item, which need not be composed on the first frame, and
    // a single try that missed left Radio with nothing focused until a key was pressed (P-87).
    LaunchedEffect(Unit) { firstFocus.requestFocusRetrying() }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) {
                Column(Modifier.fillMaxSize().padding(start = 48.dp, top = 32.dp, end = 48.dp)) {
                    ScreenHeader(title = "Radio", room = room, onBack = onBack) { StayPin(afterPlaying) }
                    Spacer(Modifier.height(24.dp))
                    Row(Modifier.fillMaxSize()) {
                        LazyColumn(
                            modifier = Modifier.width(240.dp).fillMaxHeight(),
                            contentPadding = PaddingValues(bottom = 48.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // A stream's own address, one press up from Popular, where focus starts: the
                            // directory is the cheap path on a remote, and typing the exception.
                            item(key = "url") {
                                AppButton(
                                    onClick = { viewModel.openUrl() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (byUrl) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                                            else Modifier
                                        ),
                                ) { Text("Play a URL", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            items(viewModel.categories) { category ->
                                val isSelected = category == selected && !byUrl
                                AppButton(
                                    onClick = { viewModel.select(category) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (category == selected) Modifier.focusRequester(firstFocus) else Modifier)
                                        .then(
                                            if (isSelected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                                            else Modifier
                                        ),
                                ) { Text(category.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                        Spacer(Modifier.width(32.dp))
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            if (byUrl) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("A stream's address", style = MaterialTheme.typography.titleMedium)
                                SearchField(
                                    value = address,
                                    placeholder = "http://…",
                                    onValueChange = { address = it },
                                    onSearch = { viewModel.playUrl(address, onDone = onPlayed) },
                                    url = true,
                                    modifier = Modifier.fillMaxWidth().focusRequester(addressFocus),
                                )
                                Text(
                                    "The speaker fetches it itself, so it has to be reachable from the speaker. " +
                                        "It plays under its host's name.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (starting != null) Text("Starting…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            } else when (val s = stations) {
                                is RadioViewModel.Stations.Loading ->
                                    DotScanner(description = "Loading stations")
                                is RadioViewModel.Stations.Failed -> Column {
                                    Text(s.message, style = MaterialTheme.typography.bodyMedium)
                                    Spacer(Modifier.height(16.dp))
                                    // The button leaves with the press; its category, Popular as the screen opens, takes focus.
                                    AppButton(onClick = { firstFocus.requestFocusSafely(); viewModel.retry() }) { Text("Retry") }
                                }
                                is RadioViewModel.Stations.Loaded ->
                                    if (s.stations.isEmpty()) {
                                        Text("No stations here.", style = MaterialTheme.typography.titleMedium)
                                    } else {
                                        LazyColumn(
                                            contentPadding = PaddingValues(bottom = 48.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            items(s.stations, key = { it.url }) { station ->
                                                StationRow(
                                                    station = station,
                                                    isStarting = starting == station.url,
                                                    onClick = { viewModel.play(station, onDone = onPlayed) },
                                                )
                                            }
                                        }
                                    }
                            }
                        }
                    }
                }
                // This screen's own failures, or the bar's, which go through the player.
                (notice ?: playerState.notice)?.let { NoticeBanner(it, Modifier.align(Alignment.BottomCenter)) }
            }
            NowPlayingBar(playerState, onPlayPause = { playerViewModel.togglePlayPause() })
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StationRow(station: Station, isStarting: Boolean, onClick: () -> Unit) {
    MediaRow(
        title = station.name,
        subtitle = listOfNotNull(station.format, station.countryCode).joinToString(" · ").ifEmpty { null },
        artUrl = station.favicon,
        onClick = onClick,
    ) {
        if (isStarting) RowStatus("Starting…")
    }
}
