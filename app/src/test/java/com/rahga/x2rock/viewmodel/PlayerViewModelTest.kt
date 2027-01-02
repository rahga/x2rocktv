package com.rahga.x2rock.viewmodel

import com.rahga.x2rock.lan.FakePlayer
import com.rahga.x2rock.lan.PlayerAddressBook
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.lan.fakeHousehold
import com.rahga.x2rock.model.RepeatModes
import com.rahga.x2rock.model.isPlaying
import com.rahga.x2rock.ui.screens.playPauseGlyph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The view model against a real socket to a [FakePlayer], rather than a stubbed repository.
 *
 * Every bug found in this class so far was found by running the app on a television and
 * looking at it — the volume that read 0 before the speaker had said anything, the presses
 * that collapsed to one step, the error that never surfaced. Those are the cases here,
 * because they are the ones that actually happened.
 */
class PlayerViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()


    private lateinit var fake: FakePlayer
    private lateinit var scope: CoroutineScope
    private lateinit var household: SonosHousehold
    private lateinit var publisher: RecordingNowPlaying
    private lateinit var viewModel: PlayerViewModel
    private lateinit var groupId: String

    @Before fun setUp() {
        fake = FakePlayer().also { it.start() }
        scope = CoroutineScope(SupervisorJob())
        val book = PlayerAddressBook()
        household = fakeHousehold(fake, scope, addressBook = book)
        publisher = RecordingNowPlaying()
        viewModel = PlayerViewModel(household, publisher, testClock)

        runBlocking {
            household.connect(
                fake.seed
            )
            withTimeout(5_000) { household.state.first { it.connected } }
        }
        groupId = fake.groupId(household)
        viewModel.selectGroup(groupId, "Test Room")
    }

    @After fun tearDown() {
        household.disconnect()
        scope.cancel()
        fake.shutdown()
    }

    private suspend fun awaitVolume(volume: Int) = withTimeout(5_000) {
        viewModel.uiState.first { it.volume == volume }
    }

    // ---------------------------------------------------------------- known volume

    /**
     * Nothing re-selects the room while another screen is in front, yet the media keys and the
     * now-playing bar act through this view model. After a regroup elsewhere it must follow its
     * speakers to their new group by itself, rather than name the old one and be refused (P-43).
     */
    @Test fun `the room is followed across a regroup with nothing re-selecting it`() = runBlocking<Unit> {
        val mine = household.state.value.groups.first { it.id == groupId }
        val other = household.state.value.groups.first { it.id != groupId }
        fake.pushTopology(com.rahga.x2rock.lan.FakePlayer.groupedTopology(coordinatorRoom = other.name, memberRoom = mine.name))
        val moved = withTimeout(5_000) {
            household.state.first { s -> s.groups.none { it.id == groupId } }
        }.groups.first { mine.coordinatorId in it.playerIds }
        withTimeout(5_000) { viewModel.uiState.first { it.groupName == moved.name } }
        fake.clearHistory()

        viewModel.adjustVolume(+5)

        val sent = fake.awaitCommand(timeoutMillis = 5_000) { it.get("namespace")?.asString == "groupVolume:1" }
        assertEquals("the command named the room's new group", moved.id, sent.get("groupId").asString)
    }

    /**
     * Kitchen, added to Guest TV's party by another controller, then the party split: the host keeps
     * its id, and the player — re-anchored on the party — stayed with Guest TV while Queue went with
     * Kitchen (P-71). It follows the room chosen, with nothing re-selecting it.
     */
    @Test fun `the room leaves a party it only joined when the party splits`() = runBlocking<Unit> {
        val kitchen = household.state.value.groups.first { it.name == "Kitchen" }
        viewModel.selectGroup(kitchen.id, kitchen.name)
        fake.pushTopology(com.rahga.x2rock.lan.FakePlayer.groupedTopology(coordinatorRoom = "Guest TV", memberRoom = "Kitchen"))
        val party = withTimeout(5_000) {
            household.state.first { s -> s.groups.none { it.id == kitchen.id } }
        }.groups.first { kitchen.coordinatorId in it.playerIds }
        withTimeout(5_000) { viewModel.uiState.first { it.groupName == party.name } }
        // The party playing rewrites the group list while the room is in it: what moved the anchor.
        fake.pushPlaybackStatus(party.id, state = "PLAYBACK_STATE_PAUSED")
        withTimeout(5_000) { household.state.first { s -> s.groups.any { it.id == party.id && it.playbackState == "PLAYBACK_STATE_PAUSED" } } }

        fake.pushTopology(splitKeepingHost(party.id, hostRoom = "Guest TV", memberRoom = "Kitchen"))
        withTimeout(5_000) { household.state.first { s -> s.groups.size == 5 } }
        withTimeout(5_000) { viewModel.uiState.first { it.groupName == "Kitchen" } }
    }

    /**
     * No room yet — a household that never answered, or one still arriving — is nothing to advertise:
     * a session with a blank title is the launcher's "Unknown" card (P-91).
     */
    @Test fun `no media session is presented before there is a room`() = runBlocking<Unit> {
        val roomless = RecordingNowPlaying()
        val player = PlayerViewModel(household, roomless, testClock)
        withTimeout(5_000) { while (roomless.presenting) delay(20) }
        assertTrue("a blank title was published", roomless.metadata.isEmpty())

        player.selectGroup(groupId, "Test Room")
        withTimeout(5_000) { while (!roomless.presenting) delay(20) }
    }

    /** Nor while the household is still connecting, a room already chosen or not (P-91, P-125). */
    @Test fun `nothing is advertised while the household is still connecting`() = runBlocking<Unit> {
        val unconnected = fakeHousehold(fake, scope, addressBook = PlayerAddressBook())
        val publisher = RecordingNowPlaying()
        val player = PlayerViewModel(unconnected, publisher, testClock)
        player.selectGroup(groupId, "Test Room")
        delay(500)
        assertFalse("a session was presented before the household answered", publisher.presenting)
        assertTrue("something was published before the household answered", publisher.metadata.isEmpty())
        unconnected.disconnect()
    }

    /** P-78: a new track in the same room keeps the last one's buttons, unselected, until its read lands. */
    @Test fun `the rating buttons are held through a track change`() {
        val rated = "G1" to SonosHousehold.RatingState("Deezer", com.rahga.x2rock.smapi.Thumb.UP, SonosHousehold.RatingStyle.FAVORITE)
        assertEquals(
            "G1" to SonosHousehold.RatingState("Deezer", com.rahga.x2rock.smapi.Thumb.NONE, SonosHousehold.RatingStyle.FAVORITE),
            ratingWhileReading(rated, "G1", "track-2"),
        )
        assertNull("another room's are not shown here", ratingWhileReading(rated, "G2", "track-2"))
        assertNull("a track with nothing to rate has none", ratingWhileReading(rated, "G1", null))
    }

    /** P-61: a room last reported minutes ago is published where it is now, not where it was. */
    @Test fun `the media session is given the position now, not the last report`() {
        assertEquals(190_000, positionNow(10_000, reportedAt = 1_000, playing = true, durationMillis = 300_000, now = 181_000))
        assertEquals("paused, it has not moved", 10_000, positionNow(10_000, reportedAt = 1_000, playing = false, durationMillis = 300_000, now = 181_000))
        assertEquals("never past the track's end", 300_000, positionNow(10_000, reportedAt = 1_000, playing = true, durationMillis = 300_000, now = 9_000_000))
    }

    /** And the room selected a while after its report is published moved on by that while. */
    @Test fun `a room selected after its last report is published where it is now`() = runBlocking<Unit> {
        val other = household.state.value.groups.first { it.id != groupId }
        fake.pushPlaybackStatus(other.id, "PLAYBACK_STATE_PLAYING")
        withTimeout(5_000) { household.groupStates.first { it[other.id]?.playbackState == "PLAYBACK_STATE_PLAYING" } }
        delay(1_200)
        viewModel.selectGroup(other.id, other.name)
        val published = withTimeout(5_000) {
            while (publisher.states.lastOrNull()?.playing != true) delay(20)
            publisher.states.last()
        }
        assertTrue("published at ${published.positionMillis}, the report's own position", published.positionMillis >= 1_000)
    }

    /** P-118: the same room under a new id keeps its buttons; a room left does not carry them. */
    @Test fun `the rating buttons follow the room to a new group id`() {
        val rating = SonosHousehold.RatingState("Deezer", com.rahga.x2rock.smapi.Thumb.UP, SonosHousehold.RatingStyle.FAVORITE)
        assertEquals("G2" to rating, ratingFollowing("G1" to rating, "G1", "G2", followed = true))
        assertEquals("left, it stays keyed to the room left", "G1" to rating, ratingFollowing("G1" to rating, "G1", "G2", followed = false))
        assertEquals("another room's stays its own", "G0" to rating, ratingFollowing("G0" to rating, "G1", "G2", followed = true))
    }

    /**
     * Regression: volume defaulted to 0, so the app claimed a speaker sitting at 12 was at
     * zero for the moment before its first `groupVolume` snapshot.
     */
    @Test fun `volume is null until the speaker has said, not zero`() {
        assertNull("volume was reported before the speaker said anything", viewModel.uiState.value.volume)
    }

    /**
     * The old regression was a Vol+ press in this window aiming at 0 + delta and turning the
     * speaker *down*, because the target was computed from a level that had not arrived. A
     * relative step has no baseline to get wrong: it moves the speaker by the step.
     */
    @Test fun `a step before a volume is known moves it by the step`() = runBlocking<Unit> {
        viewModel.adjustVolume(+5)
        fake.awaitCommand("setRelativeVolume", 3_000)
        assertEquals(5, sentDelta())
        assertEquals("no absolute level may be sent from a guess", 0, fake.commandsNamed("setVolume"))
    }

    @Test fun `muting before a volume is known sends nothing`() = runBlocking<Unit> {
        viewModel.toggleMute()
        delay(600)
        assertEquals(0, fake.commandsNamed("setMute"))
    }

    // ---------------------------------------------------------------- accumulation

    /**
     * Regression: `uiState` is purely pushed, so several presses inside the debounce window
     * all read the same unchanged volume and the speaker moved one step instead of five.
     */
    @Test fun `repeated presses accumulate into one command`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 30)
        awaitVolume(30)
        fake.clearHistory()

        repeat(4) { viewModel.adjustVolume(+5) }

        val command = fake.awaitCommand(timeoutMillis = 3_000) {
            it.get("command")?.asString == "setRelativeVolume"
        }
        assertEquals(groupId, command.get("groupId").asString)
        // Four steps, not one.
        assertEquals(20, sentDelta())
        // And one command, not four: the debounce still collapses them. Counted from the
        // fake's own log, because awaitCommand above consumed the queue entry.
        delay(600)
        assertEquals(1, fake.commandsNamed("setRelativeVolume"))
    }

    /**
     * A fixed line-out's level belongs to the amplifier it feeds, so a step is not sent and
     * the reason is said. No capture of one exists here — this household has no Port or Amp
     * set that way — so the event is the captured groupVolume shape with `fixed` true.
     */
    @Test fun `a step on a fixed volume sends nothing and says why`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 100, fixed = true)
        withTimeout(5_000) { viewModel.uiState.first { it.volumeFixed } }
        fake.clearHistory()
        viewModel.adjustVolume(+5)
        val state = withTimeout(5_000) { viewModel.uiState.first { it.notice != null } }
        assertEquals(FIXED_VOLUME, state.notice)
        delay(600)
        assertEquals(0, fake.commandsNamed("setRelativeVolume"))
    }

    /** Muted is not a reason to refuse a step: the player unmutes on either setter. */
    @Test fun `a step on a muted room is sent`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 30, muted = true)
        withTimeout(5_000) { viewModel.uiState.first { it.isMuted } }
        viewModel.adjustVolume(-5)
        fake.awaitCommand("setRelativeVolume", 3_000)
        assertEquals(-5, sentDelta())
    }

    private fun sentDelta(): Int? = fake.lastCommandBody("setRelativeVolume")?.get("volumeDelta")?.asInt

    /**
     * The pills' path, which every earlier test missed by calling `adjustVolume`: a press before the
     * first `groupVolume:1` was dropped. It moves by the finest step (P-65).
     */
    @Test fun `a pill press before a volume is known moves it by one`() = runBlocking<Unit> {
        fake.clearHistory()
        viewModel.stepVolume(+1)
        fake.awaitCommand("setRelativeVolume", 3_000)
        assertEquals(1, sentDelta())
    }

    /**
     * Presses within a burst climb 2, then 3, judged from the level plus what is still unsent, and go
     * as one. From 8 the second press is judged at 10, past the quiet cap; judged at 8 it would be 2.
     */
    @Test fun `pill presses in a burst climb and are sent as one`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 8)
        awaitVolume(8)
        fake.clearHistory()
        viewModel.stepVolume(+1)
        viewModel.stepVolume(+1)
        fake.awaitCommand("setRelativeVolume", 3_000)
        assertEquals(5, sentDelta())
        assertEquals("one send for the burst", 1, fake.commandsNamed("setRelativeVolume"))
    }


    // ---------------------------------------------------------------- play modes

    /** Toggling derives from the pushed state, so it must reflect what the speaker said. */
    @Test fun `toggling shuffle sends every flag, based on current state`() = runBlocking<Unit> {
        fake.push(
            "playback:1", "playbackStatus",
            """{"playbackState":"PLAYBACK_STATE_PLAYING","playModes":{"repeat":true,"repeatOne":false,"shuffle":false,"crossfade":false}}""",
            groupId,
        )
        withTimeout(5_000) { viewModel.uiState.first { it.repeat == RepeatModes.ALL } }
        fake.clearHistory()

        viewModel.toggleShuffle()
        fake.awaitCommand("setPlayModes", 3_000)
        val modes = fake.lastCommandBody("setPlayModes")!!.getAsJsonObject("playModes")
        assertTrue("shuffle should have been turned on", modes.get("shuffle").asBoolean)
        // The repeat the speaker reported must survive a shuffle toggle.
        assertTrue("repeat was cleared by toggling shuffle", modes.get("repeat").asBoolean)
    }

    // ---------------------------------------------------------------- going back

    /**
     * The captured station status refuses skip, seek and going back. The remote's keys and the
     * system's controls come through the same functions as the pane's buttons, which are not
     * drawn there — so nothing is sent, and nothing said: the player used to be asked and to
     * answer ERROR_DISALLOWED_BY_POLICY.
     */
    @Test fun `a skip or seek the source forbids is ignored, not sent`() = runBlocking<Unit> {
        fake.pushFixture("radioPlaybackStatus", groupId)
        withTimeout(5_000) { viewModel.uiState.first { !it.actions.canSkip && !it.actions.canSeek } }
        fake.clearHistory()

        viewModel.skipToNextTrack()
        viewModel.skipToPreviousTrack()
        viewModel.seekBy(10_000)
        viewModel.seekTo(0)
        delay(600)

        assertEquals(0, fake.commandsNamed("skipToNextTrack"))
        assertEquals(0, fake.commandsNamed("skipToPreviousTrack"))
        assertEquals(0, fake.commandsNamed("seek"))
        assertNull("a control that is not drawn must not answer either", viewModel.uiState.value.notice)
    }

    /**
     * The pane draws no seek bar without a duration — a station, a TV input — and the remote's
     * fast-forward and rewind come through the same function, so they must not seek there either.
     */
    @Test fun `a relative seek with no duration to seek within is not sent`() = runBlocking<Unit> {
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_PLAYING")
        withTimeout(5_000) { viewModel.uiState.first { it.actions.canSeek && it.durationMillis == 0L } }
        fake.clearHistory()

        viewModel.seekBy(10_000)
        delay(600)

        assertEquals(0, fake.commandsNamed("seek"))
    }

    /**
     * The captured status is a queue's first track: `canSkipToPrevious` false, `canSeek` true —
     * what shuffle reports on every track. Prev there goes back to the start of the track, as
     * the Sonos app's does, rather than asking for a previous track the player says is not
     * there.
     */
    @Test fun `going back with no previous track restarts this one`() = runBlocking<Unit> {
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_PLAYING")
        withTimeout(5_000) { viewModel.uiState.first { it.actions.canSeek && !it.actions.canSkipToPrevious } }
        assertTrue("Prev would not be drawn", viewModel.uiState.value.actions.canGoBack)
        fake.clearHistory()

        viewModel.skipToPreviousTrack()

        fake.awaitCommand("seek", 3_000)
        assertEquals(0, fake.lastCommandBody("seek")!!.get("positionMillis").asInt)
        assertEquals(0, fake.commandsNamed("skipToPreviousTrack"))
    }

    /**
     * A second press before the speaker has pushed where the first one landed aims from the first
     * one's target, not from the position it pushed before it. The target used to be dropped as
     * soon as the command was sent, and the push that moves the position comes later, so a press
     * in between went back to the old position (outside review, 2026-10-08).
     */
    @Test fun `a second seek before the new position is pushed aims from the first`() = runBlocking<Unit> {
        fake.pushFixture("metadataStatus", groupId)
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_PAUSED")
        withTimeout(5_000) { viewModel.uiState.first { it.playbackState == "PLAYBACK_STATE_PAUSED" && it.actions.canSeek && it.durationMillis > 0 } }
        val start = viewModel.uiState.value.positionMillis
        fake.clearHistory()

        viewModel.seekBy(10_000)
        fake.awaitCommand("seek", 3_000)
        // Sent, and nothing pushed since: the speaker has not said where it is now.
        kotlinx.coroutines.delay(100)
        fake.clearHistory()
        viewModel.seekBy(10_000)

        fake.awaitCommand("seek", 3_000)
        assertEquals(start + 20_000, fake.lastCommandBody("seek")!!.get("positionMillis").asLong)
    }

    /**
     * An explicit Play or Pause — the remote's own keys, a voice command — does what it says. Both
     * used to toggle, so Play to a playing room paused it (outside review, 2026-10-08).
     */
    @Test fun `explicit play and pause do what they say, never the opposite`() = runBlocking<Unit> {
        val controls = publisher.controls!!
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_PLAYING")
        withTimeout(5_000) { viewModel.uiState.first { it.playbackState == "PLAYBACK_STATE_PLAYING" } }
        fake.clearHistory()
        controls.play()
        controls.pause()
        fake.awaitCommand("pause", 3_000)
        assertEquals("Play to a playing room sent something", 0, fake.commandsNamed("play"))
        assertEquals(0, fake.commandsNamed("togglePlayPause"))

        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_PAUSED")
        withTimeout(5_000) { viewModel.uiState.first { it.playbackState == "PLAYBACK_STATE_PAUSED" } }
        fake.clearHistory()
        controls.pause()
        controls.play()
        fake.awaitCommand("play", 3_000)
        assertEquals("Pause to a paused room sent something", 0, fake.commandsNamed("pause"))
        assertEquals(0, fake.commandsNamed("togglePlayPause"))
    }

    /**
     * A room still buffering is stopped by a Pause, as the player allows, and a Play is not sent
     * again. It used to count as not playing, so a slow or stuck start could not be paused (P-142).
     */
    @Test fun `a buffering room takes a pause, and says it is playing`() = runBlocking<Unit> {
        val controls = publisher.controls!!
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_BUFFERING")
        withTimeout(5_000) { viewModel.uiState.first { it.playbackState == "PLAYBACK_STATE_BUFFERING" } }
        assertEquals("Pause", viewModel.uiState.value.playPauseGlyph().second)
        withTimeout(5_000) { while (publisher.states.lastOrNull()?.playing != true) delay(20) }
        fake.clearHistory()

        controls.play()
        controls.pause()

        fake.awaitCommand("pause", 3_000)
        assertEquals("Play to a buffering room sent something", 0, fake.commandsNamed("play"))
    }

    /** A station says it cannot pause, buffering or not: the toggle is what stops it. */
    @Test fun `a buffering station is stopped by the toggle`() = runBlocking<Unit> {
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_BUFFERING", actions = mapOf("canPause" to false))
        withTimeout(5_000) { viewModel.uiState.first { it.playbackState == "PLAYBACK_STATE_BUFFERING" && !it.actions.canPause } }
        fake.clearHistory()
        publisher.controls!!.pause()
        fake.awaitCommand("togglePlayPause", 3_000)
        assertEquals(0, fake.commandsNamed("pause"))
    }

    /** Nothing sounds yet, so the position the system is given must not have moved on. */
    @Test fun `a buffering room is published where it was reported`() = runBlocking<Unit> {
        val other = household.state.value.groups.first { it.id != groupId }
        fake.pushPlaybackStatus(other.id, "PLAYBACK_STATE_BUFFERING")
        withTimeout(5_000) { household.groupStates.first { it[other.id]?.playbackState == "PLAYBACK_STATE_BUFFERING" } }
        val reported = household.groupState(other.id).positionMillis
        delay(1_200)
        viewModel.selectGroup(other.id, other.name)
        val published = withTimeout(5_000) {
            while (publisher.states.lastOrNull()?.playing != true) delay(20)
            publisher.states.last()
        }
        assertEquals(reported, published.positionMillis)
    }

    /** A hold on the volume sets an exact level, and steps still waiting are not sent after it. */
    @Test fun `an exact level is set, and waiting steps are dropped`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 12)
        withTimeout(5_000) { viewModel.uiState.first { it.volume == 12 } }
        fake.clearHistory()
        viewModel.adjustVolume(+5)
        viewModel.setVolume(37)
        val sent = fake.awaitCommand(3_000) { it.get("command")?.asString == "setVolume" && it.get("namespace")?.asString == "groupVolume:1" }
        assertEquals(groupId, sent.get("groupId").asString)
        assertEquals(37, fake.lastCommandBody("setVolume")!!.get("volume").asInt)
        kotlinx.coroutines.delay(400)
        assertEquals("a step pressed before the exact level was still sent", 0, fake.commandsNamed("setRelativeVolume"))
    }

    // ---------------------------------------------------------------- publishing

    @Test fun `metadata reaches the system when a track arrives`() = runBlocking<Unit> {
        fake.pushFixture("metadataStatus", groupId)
        val track = withTimeout(5_000) { viewModel.uiState.first { it.trackName != null } }.trackName
        // The publisher is fed by its own collector, a moment after the UI state: read the
        // instant the state showed the track, its last entry was still the idle one.
        withTimeout(5_000) { while (publisher.metadata.lastOrNull()?.title != track) delay(20) }
        assertEquals(track, publisher.metadata.last().title)
        // And its cover, for the home screen's media card, which drew a blank without one.
        assertNotNull(viewModel.uiState.value.albumArtUrl)
        assertEquals(viewModel.uiState.value.albumArtUrl, publisher.metadata.last().artUrl)
    }

    /** The captured album names its next track; the pane's "Up next" line is read from it. */
    @Test fun `the next track reaches the pane`() = runBlocking<Unit> {
        fake.pushFixture("metadataStatus", groupId)
        val state = withTimeout(5_000) { viewModel.uiState.first { it.trackName != null } }
        assertEquals("Up next · I’ll Be Missing You — Diddy feat. 112 & Faith Evans", state.upNextLine())

        fake.pushFixture("stationMetadataStatus", groupId)
        val station = withTimeout(5_000) { viewModel.uiState.first { it.isRadio } }
        assertNull("a station names nothing to follow", station.upNextLine())
    }

    /**
     * The track's quality reaches the pane, for the caption between the seek bar's times (issue #2):
     * Apple Music's lossless track as Media Room reported it, and nothing for Plex's empty one.
     */
    @Test fun `a track's quality reaches the pane`() = runBlocking<Unit> {
        fake.pushFixture("losslessMetadataStatus", groupId)
        val lossless = withTimeout(5_000) { viewModel.uiState.first { it.trackName == "Spidersong" } }
        assertEquals("Lossless · 16-bit · 44.1 kHz", lossless.quality)
        fake.pushFixture("metadataStatus", groupId)
        val plex = withTimeout(5_000) { viewModel.uiState.first { it.trackName != null && it.trackName != "Spidersong" } }
        assertNull(plex.quality)
    }

    /**
     * The captured zones event, Bedroom's left surround unplugged: the pane names the speaker, and a
     * room whose bonded speakers are all connected says nothing.
     */
    @Test fun `a disconnected bonded speaker is named at the top of the pane`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val bedroom = groups.first { it.name == "Bedroom" }
        val livingRoom = groups.first { it.name == "Living Room" }
        // The fake has said nothing about Bedroom's playback until a status for it is pushed.
        fake.pushFixture("metadataStatus", bedroom.id)
        viewModel.selectGroup(bedroom.id, bedroom.name)
        fake.pushFixture("activeZonesChange")
        val named = withTimeout(5_000) { viewModel.uiState.first { it.offlineSpeakers != null } }
        assertEquals("Left Surround Speaker Disconnected", named.offlineSpeakers)

        fake.pushFixture("metadataStatus", livingRoom.id)
        viewModel.selectGroup(livingRoom.id, livingRoom.name)
        val other = withTimeout(5_000) { viewModel.uiState.first { it.groupName == "Living Room" } }
        assertNull(other.offlineSpeakers)
    }

    @Test fun `offline speakers are named by the channel they play`() {
        assertEquals("Right Surround Speaker Disconnected", offlineSpeakersLine(listOf(setOf("RR"))))
        assertEquals("Sub Disconnected", offlineSpeakersLine(listOf(setOf("SW"))))
        assertEquals("Right Speaker Disconnected", offlineSpeakersLine(listOf(setOf("RF"))))
        assertEquals("Surround Speakers Disconnected", offlineSpeakersLine(listOf(setOf("LR"), setOf("RR"))))
        assertEquals(
            "Surround Speakers and Sub Disconnected",
            offlineSpeakersLine(listOf(setOf("RR"), setOf("SW"), setOf("LR"))),
        )
        assertEquals("Left Surround Speaker and Sub Disconnected", offlineSpeakersLine(listOf(setOf("LR"), setOf("SW"))))
        assertEquals("2 Subs Disconnected", offlineSpeakersLine(listOf(setOf("SW"), setOf("SW"))))
        assertEquals("Bonded Speaker Disconnected", offlineSpeakersLine(listOf(emptySet())))
    }

    /** Media keys and voice transport arrive here; they must reach the speaker. */
    @Test fun `a transport control from the system reaches the player`() = runBlocking<Unit> {
        assertNotNull("nothing attached to the publisher", publisher.controls)
        publisher.controls!!.next()
        val command = fake.awaitCommand(timeoutMillis = 3_000) {
            it.get("command")?.asString == "skipToNextTrack"
        }
        assertEquals(groupId, command.get("groupId").asString)
    }

    /**
     * Regression, found on the television: a soundbar playing TV audio carries no track
     * metadata, and the session was reporting STATE_NONE for it. The system then treats the
     * session as inactive, so media keys and voice transport do nothing — for precisely the
     * room most likely to be in use.
     */
    @Test fun `a playing room with no track still reports playing`() = runBlocking<Unit> {
        fake.push(
            "playback:1", "playbackStatus",
            """{"playbackState":"PLAYBACK_STATE_PLAYING"}""",
            groupId,
        )
        withTimeout(5_000) { viewModel.uiState.first { it.playbackState.isPlaying() } }
        // Waited for, not read off the end: the publisher can be told a moment after the UI state
        // turns, and the state published before the push is already in the list — under load on
        // 2026-10-11 the test read that one. Never published as playing fails here, by timing out.
        val published = withTimeout(5_000) {
            while (publisher.states.lastOrNull()?.playing != true) delay(20)
            publisher.states.last()
        }
        assertFalse("a playing room with no title was published as idle", published.idle)
    }

    /**
     * A soundbar on its HDMI input is not media this app is playing, so it advertises no
     * session at all.
     *
     * The Google TV home screen carries a card for every active session, and for a room with
     * no track it read "Unknown · x2rock · Unknown" — a row on the launcher saying nothing,
     * for a source the television already controls.
     */
    @Test fun `a room on its TV input advertises no session`() = runBlocking<Unit> {
        assertTrue("should start out presenting", publisher.presenting)
        fake.pushFixture("tvMetadataStatus", groupId)
        withTimeout(5_000) {
            viewModel.uiState.first { it.onTvInput }
        }
        withTimeout(5_000) {
            while (publisher.presenting) delay(20)
        }
    }

    /**
     * Idle is a different case and must keep its session: a play key, or a voice "play in the
     * living room", has to land somewhere, and idle is exactly when one is worth acting on.
     */
    @Test fun `an idle room still advertises a session`() = runBlocking<Unit> {
        fake.push("playback:1", "playbackStatus", """{"playbackState":"PLAYBACK_STATE_IDLE"}""", groupId)
        withTimeout(5_000) { viewModel.uiState.first { !it.isLoading } }
        delay(300)
        assertTrue("an idle room dropped its session", publisher.presenting)
    }

    /** And the title is never blank, which is what the launcher rendered as "Unknown". */
    @Test fun `a room with no track publishes its own name, not an empty title`() = runBlocking<Unit> {
        fake.push("playback:1", "playbackStatus", """{"playbackState":"PLAYBACK_STATE_IDLE"}""", groupId)
        withTimeout(5_000) {
            while (publisher.metadata.isEmpty()) delay(20)
        }
        val published = publisher.metadata.last()
        // The room's name: the one it was selected under, or the fixture's own once the topology
        // lands and renames it. Which of the two is last published is timing, not behaviour.
        assertTrue("title was ${published.title}", published.title in setOf("Test Room", "Dining Room"))
        assertTrue("the subtitle was blank too", !published.artist.isNullOrBlank())
        assertFalse("the transport's word, not the room's", published.artist == "Idle")
    }

    // ---------------------------------------------------------------- media session actions

    /**
     * A live station refuses skip, previous and seek, and the session must not offer them:
     * the launcher's media card and a voice "next" act on what it advertises. The captured
     * radio status is a SomaFM stream with `canSkip`, `canSkipToPrevious` and `canSeek` false.
     */
    @Test fun `the media session offers only what the source permits`() = runBlocking<Unit> {
        fake.pushFixture("radioPlaybackStatus", groupId)
        withTimeout(5_000) { viewModel.uiState.first { it.isRadio || !it.actions.canSkip } }
        val published = withTimeout(5_000) {
            while (publisher.states.lastOrNull()?.actions?.canSkip != false) delay(20)
            publisher.states.last().actions
        }
        assertFalse("a station was offered a skip", published.canSkip)
        assertFalse(published.canSkipToPrevious)
        assertFalse("a station with no duration was offered a seek", published.canSeek)
    }

    // ---------------------------------------------------------------- failed commands

    @Test fun `a refused command says so on the pane`() = runBlocking<Unit> {
        fake.refuse("togglePlayPause")
        viewModel.togglePlayPause()
        val state = withTimeout(5_000) { viewModel.uiState.first { it.notice != null } }
        assertEquals("Couldn't play or pause: ERROR_COMMAND_FAILED", state.notice)
    }

    /**
     * A press while a send is still in flight leaves that send alone and sends its own step: a
     * send past its debounce is never cancelled now (a cancel before the frame was written lost the
     * step). The reply is held so the second press lands mid-command. Nothing is said, nothing lost.
     */
    @Test fun `a press during a volume send in flight sends its own step and says nothing`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 20)
        awaitVolume(20)
        fake.holdRepliesTo("setRelativeVolume")
        viewModel.adjustVolume(+5)
        fake.awaitCommand("setRelativeVolume", 5_000)
        viewModel.adjustVolume(+5)
        fake.releaseReplies()
        fake.awaitCommand("setRelativeVolume", 5_000)
        delay(500)
        assertNull("a cancelled send was reported as a failure", viewModel.uiState.value.notice)
        // The first step had already gone when it was cancelled, so the second sends its own.
        assertEquals("a step was sent twice", 5, sentDelta())
    }

    /** UPnP off takes the queue away and puts the reason on the pane; on again restores it. */
    @Test fun `the pane follows the household's UPnP switch`() = runBlocking<Unit> {
        fake.setUpnpAllowed(false)
        withTimeout(5_000) { viewModel.uiState.first { it.upnpOff } }
        fake.setUpnpAllowed(true)
        withTimeout(5_000) { viewModel.uiState.first { !it.upnpOff } }
    }

    // ---------------------------------------------------------------- playback errors

    @Test fun `a room that failed to play says why on the pane`() = runBlocking<Unit> {
        fake.pushFixture("playbackError", groupId)
        val state = withTimeout(5_000) { viewModel.uiState.first { it.playbackError != null } }
        assertEquals("Couldn't play this: found nothing it could play", state.playbackError)
    }

    // ---------------------------------------------------------------- ratings

    /**
     * Nothing loaded at all is the deterministic case to test without a real music-service
     * endpoint to talk to (there is no `FakePlayer` for UPnP/SMAPI, unlike the socket):
     * `household.rate` fails before it ever leaves the LAN, and the point here is only that
     * the failure reaches the UI as a message rather than vanishing into a swallowed
     * exception the way the other transport commands' `runCatching` would let it.
     */
    @Test fun `a failed rating attempt surfaces a message rather than nothing`() = runBlocking<Unit> {
        viewModel.rateUp()
        val state = withTimeout(5_000) { viewModel.uiState.first { it.notice != null } }
        assertEquals("Couldn't rate this track: nothing rateable is playing in this room", state.notice)
    }

    // ---------------------------------------------------------------- failure

    /**
     * Regression: the error was carried only on the branch that has group state, which a
     * teardown clears — so a dead household spun forever instead of saying so.
     */
    @Test fun `losing the household surfaces an error rather than a spinner`() = runBlocking<Unit> {
        fake.pushGroupVolume(groupId, 20)
        awaitVolume(20)

        fake.dropConnection()
        val state = withTimeout(20_000) { viewModel.uiState.first { it.error != null } }
        assertFalse("still claiming to be loading", state.isLoading)
        assertNotNull(state.error)
    }

    /**
     * Volume steps belong to the room they were pressed in. +5 in one room and then +1 in another,
     * inside the debounce, used to arrive as +6 in the second (outside review, 2026-10-08). The
     * first room's steps are sent to it on leaving, and the second room gets only its own.
     */
    @Test fun `volume steps go to the room they were pressed in`() = runBlocking<Unit> {
        val other = household.state.value.groups.first { it.id != groupId }
        fake.clearHistory()
        // All inside one debounce window, as quick presses either side of a room change are.
        viewModel.adjustVolume(+5)
        viewModel.selectGroup(other.id, other.name)
        viewModel.adjustVolume(+1)
        val deltas = mutableMapOf<String, Int>()
        repeat(2) {
            val sent = fake.awaitCommand(3_000) { it.get("command")?.asString == "setRelativeVolume" }
            deltas[sent.get("groupId").asString] = sentDelta()!!
        }
        assertEquals("each room gets only the steps pressed in it", mapOf(groupId to 5, other.id to 1), deltas)
    }

    /** A seek pending in one room is not the next room's starting point. */
    @Test fun `a pending seek does not become another room's baseline`() = runBlocking<Unit> {
        val other = household.state.value.groups.first { it.id != groupId }
        fake.pushFixture("metadataStatus", other.id)
        fake.pushPlaybackStatus(other.id, state = com.rahga.x2rock.model.PlaybackStates.PAUSED)
        withTimeout(5_000) { household.groupStates.first { it[other.id]?.playbackState == com.rahga.x2rock.model.PlaybackStates.PAUSED && it[other.id]?.track != null } }
        viewModel.seekTo(60_000)
        viewModel.selectGroup(other.id, other.name)
        withTimeout(5_000) { viewModel.uiState.first { it.groupName == other.name && it.playbackState == com.rahga.x2rock.model.PlaybackStates.PAUSED } }
        viewModel.seekBy(10_000)
        val sent = fake.awaitCommand(3_000) { it.get("command")?.asString == "seek" && it.get("groupId")?.asString == other.id }
        assertEquals(other.id, sent.get("groupId").asString)
        assertEquals("new room's zero position inherited the old room's pending seek", 10_000L,
            fake.lastCommandBody("seek")!!.get("positionMillis").asLong)
    }

}
