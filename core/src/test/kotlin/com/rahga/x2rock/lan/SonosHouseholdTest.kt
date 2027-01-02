package com.rahga.x2rock.lan

import com.rahga.x2rock.model.PlaybackStates
import com.rahga.x2rock.model.RepeatModes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Behaviour of the live household, against a [FakePlayer] rather than real speakers.
 *
 * These are the checks that previously existed only as throwaway scripts pointed at one
 * particular set of hardware on one particular network.
 */
class SonosHouseholdTest {


    private lateinit var fake: FakePlayer
    private lateinit var scope: CoroutineScope
    private lateinit var household: SonosHousehold
    private lateinit var seeds: FakeSeedStore


    /** Always seeded: an unseeded connect would run real SSDP and find the actual house. */

    @Before fun setUp() {
        fake = FakePlayer().also { it.start() }
        scope = CoroutineScope(SupervisorJob())
        seeds = FakeSeedStore(held = fake.seed)
        val book = PlayerAddressBook()
        household = fakeHousehold(fake, scope, addressBook = book, seeds = seeds)
    }

    @After fun tearDown() {
        household.disconnect()
        scope.cancel()
        fake.shutdown()
    }

    private fun connected() = runBlocking {
        household.connect(fake.seed)
        withTimeout(5_000) { household.state.first { it.connected } }
    }

    /**
     * The handshake is made to the `sonos-<MAC>.local` name the certificate is issued for,
     * with the address supplied by the address book — so this passing means hostname
     * verification passed honestly, not that it was disabled.
     */
    @Test fun `connects by the certificate hostname and learns the household`() {
        val state = connected()
        assertEquals(fake.householdId, state.householdId)
        // The captured topology, five groups and all, not a convenient single one.
        assertEquals(5, state.groups.size)
        assertTrue(state.groups.any { it.name == "Dining Room" })
    }

    /**
     * Both captures are real: the first off a queue of tracks, the second off a live stream.
     * Contrasted deliberately — asserting the stream's falses alone would pass just as well
     * against a parser that returned false for everything.
     */
    @Test fun `a live stream permits neither skipping nor pausing`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.actions?.canSkip == true } }
        assertTrue("the queue capture must permit skipping, or the rest proves nothing",
            household.groupState(groupId).actions.canSkip)
        assertTrue(household.groupState(groupId).actions.canPause)

        fake.pushFixture("radioPlaybackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.actions?.canSkip == false } }
        val actions = household.groupState(groupId).actions
        assertFalse(actions.canSkip)
        assertFalse(actions.canSkipToPrevious)
        assertFalse(actions.canSeek)
        assertFalse(actions.canShuffle)
        assertFalse(actions.canRepeat)
        assertFalse(actions.canCrossfade)
        // The one that is easy to miss: a live stream stops, it does not pause.
        assertFalse(actions.canPause)
        assertTrue(actions.canStop)
    }

    /**
     * The two kinds of radio are not the same shape, which is why the artwork and the
     * controls are decided separately.
     *
     * A service station — captured off iHeartRadio — carries a real track, an artist and a
     * station logo, and no `streamInfo` whatever. A stream loaded by URL carries the
     * opposite: `streamInfo` and no track at all. Both are stations, and both refuse to
     * skip; only one of them has anything to draw.
     */
    @Test fun `a service station carries a track and a logo where a URL stream carries neither`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("stationMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.isRadio == true } }
        val station = household.groupState(groupId)
        assertEquals("You're Still The One", station.track?.name)
        assertEquals("Shania Twain", station.track?.artist?.name)
        assertNotNull("a service station has a logo to draw", station.container?.imageUrl)
        assertNull("and says nothing in streamInfo", station.streamInfo)
        assertNull("nor what comes next", station.nextTrack)

        fake.pushFixture("radioMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.streamInfo != null } }
        val stream = household.groupState(groupId)
        assertTrue("a URL stream is radio too", stream.isRadio)
        assertNull("but has no track", stream.track)
        assertNull("and nothing to draw", stream.container?.imageUrl)
    }

    /** What a source *is*, which decides its artwork rather than its controls. */
    @Test fun `a station is recognised as radio`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.track != null } }
        assertFalse("an album is not radio", household.groupState(groupId).isRadio)
        // A queue names what follows; the captured album does.
        assertEquals("I’ll Be Missing You", household.groupState(groupId).nextTrack?.name)
        assertEquals("Diddy feat. 112 & Faith Evans", household.groupState(groupId).nextTrack?.artist?.name)

        fake.pushFixture("radioMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.isRadio == true } }
        assertTrue(household.groupState(groupId).isRadio)
        assertNull("a stream's metadata replaces the album's next item", household.groupState(groupId).nextTrack)
    }

    /**
     * Both captures are real, contrasted deliberately — asserting the Live station's `false`
     * alone would pass just as well against a parser that returned `false` for everything.
     *
     * A Plex queue track (`metadataStatus`) carries a real `id`; iHeartRadio's own "Love
     * Songs Radio" (`stationMetadataStatus`) — a Live broadcast, the household's actual
     * ordinary listening — has a track with a name and an artist but **no `id` field at
     * all**, verified against the real household 2026-09-12. `hasTrackId` is where a rating
     * check starts, so a fixture set with only the unrateable case could never fail it.
     */
    @Test fun `hasTrackId follows the track's own id, not whether it is radio`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.track != null } }
        assertTrue("a real service track id must read as rateable",
            household.groupState(groupId).hasTrackId)

        fake.pushFixture("stationMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.isRadio == true } }
        assertFalse("a Live broadcast's track carries no id and cannot be rated",
            household.groupState(groupId).hasTrackId)
    }

    /**
     * A stream loaded by URL, captured off SomaFM: no `currentItem`, no track object, and a
     * `streamInfo` that is the only thing it can say it is playing.
     */
    @Test fun `a URL stream reports its now-playing through streamInfo`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("radioMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.streamInfo != null } }
        val state = household.groupState(groupId)
        assertEquals("Blancmange - Don't Tell Me", state.streamInfo)
        // The premise of the whole field: the capture really does carry no track, so nothing
        // else in the app could have named what is playing.
        assertNull("the fixture must carry no track, or this proves nothing", state.track)
        assertEquals("ice1.somafm.com", state.container?.name)
    }

    /** A station between titles sends an empty string, which must read as absent. */
    @Test fun `a blank streamInfo is treated as absent`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("radioMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.streamInfo != null } }
        fake.push(
            "playbackMetadata:1", "metadataStatus",
            """{"container":{"name":"ice1.somafm.com"},"streamInfo":"   "}""",
            groupId,
        )
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.streamInfo == null } }
        assertNull(household.groupState(groupId).streamInfo)
    }

    @Test fun `a soundbar's home theatre options are read from the settings namespace`() = runBlocking {
        val state = connected()
        val soundbar = state.players.first { TvSoundbar.hasHdmi(it.id, state) }
        val ht = household.playerSettings(soundbar.id).homeTheater
        assertNotNull(ht)
        // The values the captured Beam actually held, not a convenient pair: enhancement on
        // with a level behind it, which is the case a plain Boolean would have flattened.
        assertFalse(ht!!.nightMode)
        assertTrue(ht.enhanceDialog)
        assertEquals(1, ht.enhanceDialogLevel)
    }

    @Test fun `writing a home theatre setting is refused for a speaker with no TV input`() = runBlocking {
        val state = connected()
        val plain = state.players.first { !TvSoundbar.hasHdmi(it.id, state) }
        var refused = false
        try {
            household.setNightMode(plain.id, true)
        } catch (e: IllegalArgumentException) {
            refused = true
        }
        assertTrue("a speaker with no HDMI socket was allowed to set night mode", refused)
    }

    @Test fun `subscribes to the group-scoped namespaces on the coordinator`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)
        // In any order: a group's namespaces are subscribed at once (see the test below).
        val wanted = setOf("playback:1", "playbackMetadata:1", "groupVolume:1")
        val seen = mutableSetOf<String>()
        while (!seen.containsAll(wanted)) {
            val cmd = fake.awaitCommand {
                it.get("command")?.asString == "subscribe" && it.get("groupId")?.asString == groupId &&
                    it.get("namespace")?.asString in wanted
            }
            // Group scope, addressed to the group — not a playerId.
            assertNull(cmd.get("playerId"))
            seen += cmd.get("namespace").asString
        }
    }

    /**
     * Once each. The groups:1 subscription starts a catch-up with its first event, and it used to
     * run alongside setup's own pass, so every group was subscribed twice on every connect — seen
     * in the app's own command log against the home household.
     */
    @Test fun `each group is subscribed once at connect`() = runBlocking<Unit> {
        connected()
        delay(1_000)
        val groups = household.state.value.groups.size
        listOf("playback:1", "playbackMetadata:1", "groupVolume:1", "sleepTimer:1").forEach { namespace ->
            assertEquals("$namespace subscribed more than once a group", groups, fake.commandsNamed("subscribe", namespace))
        }
    }

    @Test fun `a pushed event with no success reaches the state flow`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushGroupVolume(groupId, 37)
        val volume = withTimeout(5_000) {
            household.groupStates.first { it[groupId]?.volume != null }[groupId]!!.volume!!
        }
        assertEquals(37, volume.volume)
    }

    /** Regression: absent playModes used to reset shuffle and repeat to off. */
    /**
     * The captured error, between two captured statuses. It must change nothing a status
     * would — x2rock's version reset every capability to false on each failed stream — and
     * it must outlast the IDLE statuses a failed stream sends, or it is gone before anyone
     * reads it. Only playing again clears it.
     */
    @Test fun `a playback error is kept as an error, not read as a status`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fake.pushFixture("radioPlaybackStatus", groupId)
        val playing = withTimeout(5_000) {
            household.groupStates.first { it[groupId]?.playbackState == PlaybackStates.PLAYING }
        }.getValue(groupId)

        fake.pushFixture("playbackError", groupId)
        val failed = withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError != null } }
            .getValue(groupId)
        assertEquals("ERROR_NO_PLAYABLE_CONTENT", failed.lastError?.reason)
        assertEquals("Couldn't play this: found nothing it could play", failed.lastError?.describe())
        assertEquals("the error must not touch what the source permits", playing.actions, failed.actions)
        assertEquals(playing.playMode, failed.playMode)
        assertEquals(playing.playbackState, failed.playbackState)

        fake.pushFixture("playbackStatus", groupId)
        val idle = withTimeout(5_000) {
            household.groupStates.first { it[groupId]?.playbackState == PlaybackStates.IDLE }
        }.getValue(groupId)
        assertNotNull("an idle status after a failure does not answer it", idle.lastError)

        fake.pushFixture("radioPlaybackStatus", groupId)
        withTimeout(5_000) {
            household.groupStates.first {
                it[groupId]?.playbackState == PlaybackStates.PLAYING && it[groupId]?.lastError == null
            }
        }
    }

    /**
     * Something else loaded answers a failure too: on the Shield, a room put back on its own
     * queue after a dead stream, still idle, went on saying "Couldn't play this". The same
     * source arriving again must not clear it — the failed stream's own metadata comes first.
     */
    @Test fun `a playback error clears when the source changes, not when it repeats`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fake.pushFixture("stationMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.isRadio == true } }
        fake.pushFixture("playbackError", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError != null } }

        fake.pushFixture("stationMetadataStatus", groupId)
        delay(300)
        assertNotNull("the same source again is not an answer", household.groupState(groupId).lastError)

        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError == null } }
    }

    /** Off a queue nothing walks by itself, so another title in the same source is somebody's doing. */
    @Test fun `a playback error off a queue clears on a new track of the same source`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fake.pushFixture("stationMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.isRadio == true } }
        fake.pushFixture("playbackError", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError != null } }

        val next = FakePlayer.fixture("event.stationMetadataStatus.json")
        next.getAsJsonObject("currentItem").getAsJsonObject("track").addProperty("name", "Another song")
        fake.push("playbackMetadata:1", "metadataStatus", next.toString(), groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError == null } }
    }

    /**
     * P-95: a lapsed Saavn queue. The player fails each track naming Saavn, then gives up with an
     * error naming nothing; that last one used to replace them, and the pane said only "found
     * nothing it could play". Both captured off the office One SL, 2026-10-23.
     */
    @Test fun `a queue the player gives up on still names the service that failed`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fun error(name: String) = fake.push("playback:1", "playbackError", FakePlayer.fixtureText(name), groupId)

        error("event.playbackError.serviceTrack.json")
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError?.trackName != null } }
        assertEquals(
            "Couldn't play God Mode (From \"Karuppu\") from Saavn: lost the connection",
            household.groupState(groupId).lastError?.describe(),
        )

        error("event.playbackError.queueEnd.json")
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError?.trackName == null } }
        assertEquals("Couldn't play from Saavn: it lost the connection, or its account has lapsed", household.groupState(groupId).lastError?.describe())

        // A failure with no queue version is not that queue giving up: a dead URL says so as before.
        error("event.playbackError.json")
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError?.serviceName == null } }
        assertEquals("Couldn't play this: found nothing it could play", household.groupState(groupId).lastError?.describe())
    }

    /**
     * A cancelled TIDAL album, captured off Bedroom's Beam, 2027-01-01. The player walks the queue by
     * itself, so every error is followed by the next track's metadata; that cleared each one, and the
     * room ended on "Stopped" with nothing said. A second track failing makes it the service's.
     */
    @Test fun `a queue walked to its end keeps saying the service failed`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fun send(namespace: String, type: String, name: String) = fake.push(namespace, type, FakePlayer.fixtureText(name), groupId)
        suspend fun track(name: String) = withTimeout(5_000) { household.groupStates.first { it[groupId]?.track?.name == name } }

        // The album is already the room's source when its first track fails.
        send("playbackMetadata:1", "metadataStatus", "event.metadataStatus.queueWalk1.json")
        track("Flamenco Sketches (feat. John Coltrane, Cannonball Adderley & Bill Evans) (Alternate Take)")
        send("playback:1", "playbackError", "event.playbackError.queueWalk1.json")
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError?.trackName != null } }

        send("playbackMetadata:1", "metadataStatus", "event.metadataStatus.queueWalk2.json")
        track("Freddie Freeloader (Studio Sequence 1)")
        assertNotNull("the player moving on is not an answer", household.groupState(groupId).lastError)

        send("playback:1", "playbackError", "event.playbackError.queueWalk2.json")
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.playErrors == 2 } }
        assertEquals(
            "Couldn't play from TIDAL: it lost the connection, or its account has lapsed",
            household.groupState(groupId).lastError?.describe(),
        )

        // Another source loaded does answer it.
        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.lastError == null } }
    }

    @Test fun `a playback event without playModes leaves the play mode alone`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.push(
            "playback:1", "playbackStatus",
            """{"playbackState":"PLAYBACK_STATE_PLAYING","playModes":{"shuffle":true,"repeat":true}}""",
            groupId,
        )
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.playMode?.shuffle == true } }

        // A later event that says nothing about play modes must not clear them.
        fake.push("playback:1", "playbackStatus", """{"positionMillis":1234}""", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.positionMillis == 1234L } }

        val mode = household.groupState(groupId).playMode
        assertTrue("shuffle was cleared by an unrelated event", mode.shuffle)
        assertEquals(RepeatModes.ALL, mode.repeat)
    }

    /** Regression: positionUpdatedAt used to move even with no position, rewinding the UI. */
    @Test fun `an event without a position does not restart the progress clock`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.push("playback:1", "playbackStatus", """{"positionMillis":5000}""", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.positionMillis == 5000L } }
        val stampedAt = household.groupState(groupId).positionUpdatedAt

        fake.push("playback:1", "playbackStatus", """{"playbackState":"PLAYBACK_STATE_PAUSED"}""", groupId)
        withTimeout(5_000) {
            household.groupStates.first { it[groupId]?.playbackState == PlaybackStates.PAUSED }
        }
        assertEquals(stampedAt, household.groupState(groupId).positionUpdatedAt)
    }

    /**
     * Regression, seen on the Google TV Streamer: switching a room to its TV input left the
     * player pane showing the progress bar of the song it had just interrupted, counting up
     * towards a duration nothing was playing.
     *
     * A TV input carries no track at all — the captured fixture below has no `currentItem`
     * — and the duration was being carried over from the previous metadata rather than
     * cleared. Unlike a `playback:1` event, a metadata event states the whole of what is
     * loaded, so absent means gone.
     */
    @Test fun `switching to a TV input clears the interrupted track's duration`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)

        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.track != null } }
        fake.push("playback:1", "playbackStatus", """{"positionMillis":42000}""", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.positionMillis == 42_000L } }
        assertTrue(
            "the fixture must carry a duration, or this proves nothing",
            household.groupState(groupId).durationMillis > 0,
        )

        fake.pushFixture("tvMetadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.onTvInput == true } }

        val state = household.groupState(groupId)
        assertEquals("a TV input has no track to have a duration", 0L, state.durationMillis)
        assertEquals("nor a position in one", 0L, state.positionMillis)
    }

    /**
     * `metadataSeen` says a group has actually reported, which having a map entry does not.
     *
     * Any of the three subscriptions creates the entry, and `onTvInput` is read from metadata
     * alone — so anything judging "is this room on a TV input" from entry presence would read
     * "no" from a group that had only sent its playback snapshot. That is enough to make the
     * two-televisions ambiguity guard pass on a household where it should not.
     */
    @Test fun `a playback event alone does not count as metadata having arrived`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)

        fake.push("playback:1", "playbackStatus", """{"positionMillis":1000}""", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.positionMillis == 1000L } }
        assertFalse(
            "a playback event was taken for metadata",
            household.groupState(groupId).metadataSeen,
        )

        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.metadataSeen == true } }
    }

    /**
     * Regression: a groups event omits playbackState, which used to arrive as null. The captured
     * event — five groups, not one of them saying — rather than a hand-written stand-in.
     */
    @Test fun `a groups event without playbackState never yields null`() = runBlocking {
        connected()
        fake.push("groups:1", "groups", FakePlayer.fixtureText("event.groups.json"))
        delay(300)
        val groups = household.state.value.groups
        assertEquals(5, groups.size)
        assertTrue("a group's playbackState arrived as null", groups.all { it.playbackState != null })
    }

    /**
     * `zones:1` also sends a `zoneDefinitionsChange`, which names no connection state; read as
     * an `activeZonesChange` it would wipe the count the real one gave.
     */
    @Test fun `a zone definitions change leaves the offline count alone`() = runBlocking<Unit> {
        connected()
        fake.pushFixture("activeZonesChange")
        val offline = withTimeout(5_000) { household.state.first { it.offlineSpeakers.isNotEmpty() } }.offlineSpeakers
        fake.pushFixture("zoneDefinitionsChange")
        delay(300)
        assertEquals(offline, household.state.value.offlineSpeakers)
    }

    @Test fun `a command is addressed to the group and the player answers`() = runBlocking {
        connected()
        val groupId = fake.groupId(household)
        household.togglePlayPause(groupId)
        val cmd = fake.awaitCommand("togglePlayPause")
        assertEquals("playback:1", cmd.get("namespace").asString)
        assertEquals(groupId, cmd.get("groupId").asString)
    }

    /**
     * Album art for LAN content is served by the speaker as `http://<ip>:1400/getaa?…`.
     * Android's cleartext exemption covers `.local` names only — deliberately — so left as
     * an address every image silently fails to load.
     */
    @Test fun `player-served art is pointed at the local name`() {
        connected()
        val player = household.state.value.players.first()
        val address = java.net.URI(player.websocketUrl!!).host
        val hostname = PlayerNames.localHostname(player.id)!!

        val rewritten = household.reachableArt("http://$address:1400/getaa?s=1&u=track")
        assertEquals("http://$hostname:1400/getaa?s=1&u=track", rewritten)
    }

    @Test fun `art hosted anywhere else is left alone`() {
        connected()
        val service = "https://sonos.plex.tv/img?width=300"
        assertEquals(service, household.reachableArt(service))
        // An address belonging to no player is not ours to rewrite.
        val stranger = "http://198.51.100.7:1400/getaa?s=1"
        assertEquals(stranger, household.reachableArt(stranger))
        assertEquals(null, household.reachableArt(null))
    }

    /**
     * Which rooms can take a TV input, from the captured topology.
     *
     * The household this was captured from is a good test of the distinction, because
     * "several speakers" and "has an HDMI socket" cut across each other:
     *
     * ```
     *   Living Room  Beam + Sub + 2x Play:1   bonded, soundbar
     *   Bedroom      Beam + 2x One SL         bonded, soundbar
     *   Guest TV     Beam                     single, soundbar
     *   Dining Room  2x Symfonisk bookshelf   bonded, no HDMI
     *   Kitchen      One SL                   single, no HDMI
     * ```
     *
     * So a bonded set is not a soundbar, and a soundbar need not be bonded. Only the
     * HT_PLAYBACK capability tells them apart.
     */
    @Test fun `a TV input follows the soundbar, not the number of speakers`() {
        val state = connected()
        val withTv = state.groups.filter { state.hasTvInput(it) }.map { it.name }.toSet()

        assertEquals(setOf("Living Room", "Bedroom", "Guest TV"), withTv)
    }

    /**
     * The HDMI socket belongs to a player, not to whichever one is coordinating: a soundbar
     * that joins a speaker's group still has its input.
     *
     * Needs a group with more than one player, and every group in the capture has exactly
     * one — so a check that only looked at the coordinator would pass the test above
     * unchanged. Here the coordinator is a Sonos One SL with no HDMI and the *member* is a
     * Beam, so only asking every member gets the right answer.
     */
    @Test fun `a soundbar that joined another room's group still offers its input`() = runBlocking<Unit> {
        connected()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))

        val state = withTimeout(5_000) {
            household.state.first { s -> s.groups.firstOrNull { it.name == "Kitchen" }?.playerIds?.size == 2 }
        }
        val kitchen = state.groups.first { it.name == "Kitchen" }
        assertTrue("the Beam's input was lost when it joined a speaker", state.hasTvInput(kitchen))
    }

    /**
     * Anything on the network can regroup this household at any moment — the Sonos app, a
     * voice assistant, another controller — and a regroup mints *new* group ids.
     *
     * Subscribing only at connect left every group formed afterwards with no playback,
     * metadata or volume subscription: listed, and permanently frozen.
     */
    @Test fun `a group formed by someone else gets subscribed`() = runBlocking<Unit> {
        connected()
        fake.clearHistory()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))

        val merged = withTimeout(10_000) {
            household.state.first { s -> s.groups.firstOrNull { it.name == "Kitchen" }?.playerIds?.size == 2 }
        }.groups.first { it.name == "Kitchen" }

        // The new id must be subscribed, not merely listed. In any order: a group's namespaces
        // are subscribed at once, and awaitCommand discards what it passes over, so waiting for
        // them one by one in a fixed order lost whichever arrived early.
        val wanted = setOf("playback:1", "playbackMetadata:1", "groupVolume:1")
        val seen = mutableSetOf<String>()
        while (!seen.containsAll(wanted)) {
            val sub = fake.awaitCommand(timeoutMillis = 5_000) {
                it.get("command")?.asString == "subscribe" && it.get("groupId")?.asString == merged.id
            }
            sub.get("namespace")?.asString?.let { seen += it }
        }

        // And it then receives state, which is the thing that was actually broken.
        fake.pushGroupVolume(merged.id, 42)
        val volume = withTimeout(5_000) {
            household.groupStates.first { it[merged.id]?.volume != null }[merged.id]!!.volume!!
        }
        assertEquals(42, volume.volume)
    }

    /** A group that no longer exists should not keep occupying state. */
    @Test fun `a group that disappears is forgotten`() = runBlocking<Unit> {
        connected()
        val doomed = household.state.value.groups.first { it.name == "Guest TV" }
        fake.pushGroupVolume(doomed.id, 9)
        withTimeout(5_000) { household.groupStates.first { it[doomed.id]?.volume != null } }

        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
        withTimeout(10_000) { household.groupStates.first { doomed.id !in it.keys } }
        assertTrue(doomed.id !in household.groupStates.value)
    }

    // ------------------------------------------------------------- losing one socket
    //
    // Guest TV joins Kitchen's group, so Guest TV's player is a member and nothing more: its
    // socket carries only its own volume. Kitchen's is a coordinator's.

    private fun playerSubscribes(): Int = fake.commandsNamed("subscribe", namespace = "playerVolume:1")

    /**
     * A regroup is about groups. It used to subscribe every player's level and HDMI port again
     * as well, each a round trip serialised under the catch-up lock, for speakers that had
     * not changed.
     */
    @Test fun `a topology change does not subscribe unchanged players again`() = runBlocking<Unit> {
        guestTvJoinsKitchen()
        fake.clearHistory()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
        delay(1_000)
        assertEquals(0, playerSubscribes())
    }

    /**
     * A soundbar whose port subscribe failed must be tried again, or for the whole session its
     * empty socket could not be told from a television. Once marked done after its level alone.
     */
    @Test fun `a soundbar whose port subscribe failed is tried again at the next catch-up`() = runBlocking<Unit> {
        fake.refuse("hdmi:1/subscribe")
        val state = connected()
        val beam = state.groups.first { it.name == "Guest TV" }.coordinatorId
        // The refused subscribe has to have gone out before the refusal is lifted.
        fake.awaitCommand(timeoutMillis = 5_000) { it.get("namespace")?.asString == "hdmi:1" && it.get("playerId")?.asString == beam }
        fake.allow("hdmi:1/subscribe")
        fake.clearHistory()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
        fake.awaitCommand(timeoutMillis = 5_000) {
            it.get("namespace")?.asString == "hdmi:1" && it.get("playerId")?.asString == beam
        }
    }

    /** A member's socket went; its subscriptions went with it, and the next catch-up redoes them. */
    @Test fun `a player whose socket was lost is subscribed again at the next catch-up`() = runBlocking<Unit> {
        val (member, _) = guestTvJoinsKitchen()
        fake.dropConnection(member)
        withTimeout(5_000) { household.playerVolumes.first { member !in it } }
        fake.clearHistory()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
        fake.awaitCommand(timeoutMillis = 5_000) {
            it.get("namespace")?.asString == "playerVolume:1" && it.get("playerId")?.asString == member
        }
    }

    private fun guestTvJoinsKitchen(): Pair<String, String> = runBlocking {
        connected()
        val before = household.state.value
        val member = before.groups.first { it.name == "Guest TV" }.coordinatorId
        val coordinator = before.groups.first { it.name == "Kitchen" }.coordinatorId
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
        withTimeout(10_000) {
            household.state.first { s -> s.groups.none { it.coordinatorId == member } }
        }
        // The catch-up has finished once the new group is subscribed on Kitchen.
        val joined = household.state.value.groups.first { it.coordinatorId == coordinator }.id
        fake.pushGroupVolume(joined, 42)
        withTimeout(10_000) { household.groupStates.first { it[joined]?.volume != null } }
        fake.pushPlayerVolume(member, volume = 9)
        withTimeout(5_000) { household.playerVolumes.first { it[member]?.volume == 9 } }
        member to coordinator
    }

    /**
     * One speaker in a group losing power must cost that speaker's level and nothing else.
     * It used to rebuild the household — every room blank, every subscription redone — and
     * again on every reconnect it then failed.
     */
    @Test fun `a member's lost socket leaves the household standing`() = runBlocking<Unit> {
        val (member, _) = guestTvJoinsKitchen()
        val groupsBefore = household.groupStates.value.keys
        assertTrue(fake.isConnected(member))

        fake.dropConnection(member)

        withTimeout(5_000) { household.playerVolumes.first { member !in it } }
        val disconnected = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            household.state.first { !it.connected }
        }
        assertNull("losing a member's socket must not drop the session", disconnected)
        assertEquals(groupsBefore, household.groupStates.value.keys)

        // Evicted, not kept: the next command to that speaker opens a fresh socket rather
        // than failing on the dead one.
        household.setPlayerVolume(member, 10)
        assertTrue("no new socket was opened to the member", fake.isConnected(member))
        // And the dead socket's watchers stopped: two to every open socket, no more. They collect
        // flows that never complete, so they used to wait on the dead socket for good.
        assertEquals("watchers of the lost socket are still running", 2 * household.openSockets(), household.liveWatchers())
    }

    /**
     * And it comes back by itself. A member's socket dropping with the speaker still in the topology —
     * a ping timeout, a Wi-Fi blip — is no topology change, and its level waited for one (P-58).
     */
    @Test fun `a member's lost socket is subscribed again with no regroup`() = runBlocking<Unit> {
        val (member, _) = guestTvJoinsKitchen()
        // The regroup's own catch-ups finished first, or one landing after the drop brings the member
        // back by luck: they queue on the household's lock, so it has to have been free a while.
        val lock = SonosHousehold::class.java.getDeclaredField("resubscribeLock").apply { isAccessible = true }
            .get(household) as kotlinx.coroutines.sync.Mutex
        withTimeout(10_000) {
            var free = 0
            while (free < 5) { free = if (lock.isLocked) 0 else free + 1; delay(100) }
        }
        fake.clearHistory()
        fake.dropConnection(member)
        withTimeout(5_000) { household.playerVolumes.first { member !in it } }
        fake.awaitCommand(timeoutMillis = 10_000) {
            it.get("namespace")?.asString == "playerVolume:1" && it.get("command")?.asString == "subscribe" &&
                it.get("playerId")?.asString == member
        }
        fake.pushPlayerVolume(member, volume = 11)
        withTimeout(5_000) { household.playerVolumes.first { it[member]?.volume == 11 } }
        assertEquals("no topology was read to bring it back", 0, fake.commandsNamed("getGroups"))
    }

    /** The other half: a coordinator's socket carries its group's subscriptions, so it rebuilds. */
    @Test fun `a coordinator's lost socket still rebuilds the session`() = runBlocking<Unit> {
        val (_, coordinator) = guestTvJoinsKitchen()
        fake.clearHistory()

        fake.dropConnection(coordinator)

        withTimeout(15_000) { household.state.first { !it.connected } }
        withTimeout(15_000) { household.state.first { it.connected } }
        fake.awaitCommand(timeoutMillis = 5_000) {
            it.get("command")?.asString == "subscribe" && it.get("namespace")?.asString == "playback:1"
        }
    }

    /**
     * A socket being opened to a speaker that is slow to answer must not hold up a command to
     * one that is already open. The pool's lock used to be held across the handshake.
     */
    @Test fun `a slow handshake to one speaker does not block another`() = runBlocking<Unit> {
        val (member, coordinator) = guestTvJoinsKitchen()
        fake.dropConnection(member)
        withTimeout(5_000) { household.playerVolumes.first { member !in it } }
        fake.stallHandshakesTo(member, 4_000)

        val stalled = launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { household.setPlayerVolume(member, 10) } }
        // Long enough for the stalled open to be under way, well short of its stall.
        delay(300)
        val joined = household.state.value.groups.first { it.coordinatorId == coordinator }.id
        val started = System.nanoTime()
        withTimeout(2_000) { household.play(joined) }
        val tookMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue("play waited ${tookMillis}ms behind another speaker's handshake", tookMillis < 1_500)
        stalled.cancel()
    }

    /**
     * With Authentication on in the Sonos app, every Control API command is refused with
     * ERROR_NO_PERMISSION, getGroups first (x2rock, verified 2026-09-26). The player is
     * reachable and right, so its memory is kept, the error names the switch, and turning the
     * switch off is all a retry needs.
     *
     * From the remembered seed, not a passed one: that is the path that clears a seed whose
     * session failed, and the one a permission refusal must not take.
     */
    @Test fun `a household with Authentication on says so, and keeps the player it remembers`() = runBlocking<Unit> {
        fake.refuse("getGroups", "ERROR_NO_PERMISSION")
        val failure = runCatching { household.connect() }.exceptionOrNull()
        assertTrue("expected the refusal, got $failure", failure is SonosCommandException)
        val refused = household.state.value
        assertTrue(refused.authenticationRequired)
        assertEquals(AUTHENTICATION_REQUIRED, refused.error)
        assertNotNull("a refusing player is still the right one to remember", seeds.held)

        fake.allow("getGroups")
        household.connect()
        val recovered = withTimeout(5_000) { household.state.first { it.connected } }
        assertFalse(recovered.authenticationRequired)
        assertNull(recovered.error)
    }

    // ------------------------------------------------------------- the UPnP switch
    //
    // Captured off the office One SL with UPnP on (getSettingsGroup and settingsChanged, both
    // at security version 9). Off is the capture with its one attribute flipped and the
    // version moved, which is what the switch in the Sonos app does to them.

    @Test fun `a household with UPnP on reads as on`() {
        connected()
        runBlocking { fake.awaitCommand("getSettingsGroup", 5_000) }
        assertFalse(household.state.value.upnpOff)
    }

    @Test fun `the UPnP switch is followed in both directions`() = runBlocking<Unit> {
        connected()
        fake.setUpnpAllowed(false)
        withTimeout(5_000) { household.state.first { it.upnpOff } }
        fake.setUpnpAllowed(true)
        withTimeout(5_000) { household.state.first { !it.upnpOff } }
    }

    /** The session's answer goes with the session: one not read again reads as on, as the transport does. */
    @Test fun `a UPnP switch that cannot be read again after a reconnect reads as on`() = runBlocking<Unit> {
        connected()
        fake.setUpnpAllowed(false)
        withTimeout(5_000) { household.state.first { it.upnpOff } }
        fake.refuse("getSettingsGroup")
        household.onNetworkChanged()
        withTimeout(10_000) { household.state.first { it.connected && !it.upnpOff } }
    }

    /** Every settings group's version rides in every event; only a moved `security` is news. */
    @Test fun `an event at the version already read asks nothing`() = runBlocking<Unit> {
        connected()
        fake.awaitCommand("getSettingsGroup", 5_000)
        delay(200)
        val reads = fake.commandsNamed("getSettingsGroup")
        // From the seed, or it is ignored for the wrong reason and this could not fail.
        fake.push("effectiveSettings:1", "settingsChanged",
            FakePlayer.fixture("event.settingsChanged.json").toString(), groupId = null, playerId = fake.id)
        delay(500)
        assertEquals(reads, fake.commandsNamed("getSettingsGroup"))
    }

    @Test fun `only the seed's settings are followed`() = runBlocking<Unit> {
        connected()
        val other = household.state.value.players.first { it.id != fake.id }.id
        fake.setUpnpAllowed(false, playerId = other)
        delay(1_000)
        assertFalse(household.state.value.upnpOff)
    }

    // ------------------------------------------------------------- playlists

    /** The office One SL's list, one saved queue: the id is bare, and there is a track count. */
    @Test fun `playlists are listed with their bare ids`() = runBlocking<Unit> {
        connected()
        val playlist = household.playlists().playlists.single()
        assertEquals("6", playlist.id)
        assertEquals(17, playlist.trackCount)
    }

    /** Not the default: loadPlaylist appends unless told, so REPLACE must be said. */
    @Test fun `a playlist replaces the queue and plays`() = runBlocking<Unit> {
        connected()
        val group = household.state.value.groups.first().id
        household.loadPlaylist(group, "6")
        val body = fake.lastCommandBody("loadPlaylist")!!
        assertEquals("REPLACE", body.get("action").asString)
        assertEquals("6", body.get("playlistId").asString)
        assertTrue(body.get("playOnCompletion").asBoolean)
    }

    /** Adding to the queue is APPEND, said explicitly, and does not start the playlist. */
    @Test fun `a playlist added to the queue appends and does not play`() = runBlocking<Unit> {
        connected()
        household.appendPlaylist(household.state.value.groups.first().id, "6")
        val body = fake.lastCommandBody("loadPlaylist")!!
        assertEquals("APPEND", body.get("action").asString)
        assertFalse(body.get("playOnCompletion").asBoolean)
    }

    /** The captured status carries a queueVersion. */
    @Test fun `a playback status carries the queue version`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
    }

    /**
     * Sonos lists an unplugged speaker for minutes. One group whose coordinator cannot be
     * reached must cost that group, not the session: on the Shield it cost every room.
     */
    @Test fun `a listed coordinator that cannot be reached does not sink the session`() = runBlocking<Unit> {
        val groups = FakePlayer.reachableTopology().getAsJsonArray("groups").map { it.asJsonObject }
        val kitchen = groups.first { it.get("name").asString == "Kitchen" }
        fake.makeUnreachable(kitchen.get("coordinatorId").asString)

        connected()
        val state = household.state.value
        assertTrue(state.connected)
        assertNull(state.error)
        val dining = state.groups.first { it.name == "Dining Room" }.id
        fake.pushGroupVolume(dining, 42)
        withTimeout(5_000) { household.groupStates.first { it[dining]?.volume?.volume == 42 } }
    }

    /**
     * Plugged back in, with no topology change to announce it — Kitchen on the Shield was
     * listed as its own group throughout — the group must still be subscribed, by retrying.
     */
    @Test fun `a coordinator that comes back is subscribed without a topology change`() = runBlocking<Unit> {
        val groups = FakePlayer.reachableTopology().getAsJsonArray("groups").map { it.asJsonObject }
        val kitchen = groups.first { it.get("name").asString == "Kitchen" }
        val kitchenId = kitchen.get("id").asString
        fake.makeUnreachable(kitchen.get("coordinatorId").asString)
        connected()
        fake.clearHistory()

        fake.makeReachable(kitchen.get("coordinatorId").asString)
        fake.awaitCommand(timeoutMillis = 10_000) {
            it.get("command")?.asString == "subscribe" && it.get("groupId")?.asString == kitchenId
        }
    }

    /**
     * The real capture: Bedroom's left surround unplugged, every other member connected. The
     * other two zones have members too, so a parser counting members rather than disconnected
     * ones would put Living Room's four in the map and fail.
     */
    @Test fun `a bonded speaker that dropped off is held against its room, by its channel`() = runBlocking<Unit> {
        connected()
        fake.pushFixture("activeZonesChange")
        val offline = withTimeout(5_000) { household.state.first { it.offlineSpeakers.isNotEmpty() } }.offlineSpeakers
        val bedroom = household.state.value.groups.first { it.name == "Bedroom" }.coordinatorId
        assertEquals(mapOf(bedroom to listOf(setOf("LR"))), offline)
    }

    // ------------------------------------------------------------- HDMI

    /** As a Beam sends it: on its own socket, its header naming no player. */
    private fun pushHdmi(playerId: String, fixture: String) =
        fake.pushFromPlayer(playerId, "hdmi:1", "hdmiStatus", FakePlayer.fixture(fixture))

    /** Both captures: a Beam with a TV is a TV room, a Beam with an empty port is not. */
    @Test fun `a soundbar with nothing in its HDMI port has no TV input`() = runBlocking<Unit> {
        connected()
        val state = household.state.value
        val guest = state.groups.first { it.name == "Guest TV" }
        val bedroom = state.groups.first { it.name == "Bedroom" }
        assertTrue("a Beam not yet heard from counts", state.hasTvInput(guest))

        pushHdmi(guest.coordinatorId, "event.hdmiStatus.noConnection.json")
        pushHdmi(bedroom.coordinatorId, "event.hdmiStatus.json")
        val after = withTimeout(5_000) { household.state.first { it.hdmiConnection.size == 2 } }
        assertFalse(after.hasTvInput(guest))
        assertTrue(after.hasTvInput(bedroom))
    }

    /**
     * Two rooms on a TV input is an ambiguity detection refuses to guess at — unless one of
     * them has nothing plugged in, which settles it.
     */
    @Test fun `an empty HDMI port takes a room out of TV detection`() = runBlocking<Unit> {
        connected()
        val state = household.state.value
        val guest = state.groups.first { it.name == "Guest TV" }
        val bedroom = state.groups.first { it.name == "Bedroom" }
        fake.pushFixture("tvMetadataStatus", guest.id)
        fake.pushFixture("tvMetadataStatus", bedroom.id)
        withTimeout(5_000) {
            household.groupStates.first { it[guest.id]?.onTvInput == true && it[bedroom.id]?.onTvInput == true }
        }
        assertNull("two TV rooms must not be guessed between", TvSoundbar.detect(household.state.value, household.groupStates.value))

        pushHdmi(guest.coordinatorId, "event.hdmiStatus.noConnection.json")
        withTimeout(5_000) { household.state.first { it.hdmiConnection.isNotEmpty() } }
        assertEquals(bedroom.coordinatorId, TvSoundbar.detect(household.state.value, household.groupStates.value))
    }

    /**
     * The office LAN: SSDP answers nothing, mDNS answers at once. A cold start with nothing
     * remembered must still find the household.
     */
    @Test fun `a network that drops SSDP is found by mDNS`() = runBlocking<Unit> {
        val cold = fakeHousehold(fake, scope, mdns = { listOf(fake.seed) })
        try {
            cold.connect()
            withTimeout(5_000) { cold.state.first { it.connected } }
        } finally {
            cold.disconnect()
        }
    }

    /** The whole point of the seed store: a warm start skips discovery. */
    @Test fun `a successful connect is remembered`() {
        connected()
        val remembered = seeds.held
        assertNotNull(remembered)
        assertEquals(fake.id, remembered!!.id)
        assertEquals(fake.householdId, remembered.householdId)
    }

    /**
     * The socket dying must rebuild the session rather than leave it silently dead — the
     * behaviour that `connect` being one-shot used to get wrong.
     */
    @Test fun `a dropped socket reconnects and resubscribes`() = runBlocking<Unit> {
        connected()
        fake.clearHistory()

        fake.dropConnection()

        // Backoff starts at a second, so allow for it.
        withTimeout(15_000) { household.state.first { !it.connected } }
        val state = withTimeout(15_000) { household.state.first { it.connected } }
        assertEquals(5, state.groups.size)

        // And it is a real rebuild: the subscriptions are established again.
        fake.awaitCommand(timeoutMillis = 5_000) {
            it.get("command")?.asString == "subscribe" && it.get("namespace")?.asString == "playback:1"
        }
    }

    /**
     * A household remembering the fake and finding [ssdp] on discovery, connected — for the
     * reconnect tests, which need discovery the shared one does not have.
     */
    private suspend fun seededWithDiscovery(ssdp: suspend () -> List<Discovery.DiscoveredPlayer>): SonosHousehold {
        val book = PlayerAddressBook()
        return fakeHousehold(
            fake,
            scope,
            addressBook = book,
            seeds = FakeSeedStore(held = fake.seed),
            ssdp = ssdp,
        ).also {
            it.connect()
            withTimeout(5_000) { it.state.first { s -> s.connected } }
        }
    }

    /** Every state [household] passes through from now on, until the test's scope ends. */
    private fun recording(household: SonosHousehold): List<HouseholdState> =
        java.util.concurrent.CopyOnWriteArrayList<HouseholdState>().also { seen ->
            scope.launch { household.state.collect { seen += it } }
        }

    /**
     * The Shield's case: the speaker the session ran through is unplugged — there, Living Room's
     * Beam, pulled from a group. That used to put the socket's failure on screen as the error
     * and then spend the probe timeout on the very speaker that had gone, because it is the one
     * remembered. Now it is "reconnecting", never an error, and the speaker that went is passed
     * over: an unplugged one does not refuse a handshake, it stalls it, as here.
     */
    @Test fun `losing the speaker the session runs through reconnects past it, quietly`() = runBlocking<Unit> {
        connected()
        val other = household.state.value.groups.first { it.coordinatorId != fake.id }.coordinatorId
        household.disconnect()
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val local = seededWithDiscovery { listOf(Discovery.DiscoveredPlayer(other, loopback, fake.householdId)) }
        try {
            val seen = recording(local)

            fake.stallHandshakesTo(fake.id, 10_000)
            fake.dropConnection(fake.id)
            val lostAt = System.currentTimeMillis()
            withTimeout(5_000) { local.state.first { !it.connected } }
            withTimeout(15_000) { local.state.first { it.connected } }
            val took = System.currentTimeMillis() - lostAt

            assertEquals("an error was shown for an unplugged speaker", emptyList<String>(), seen.mapNotNull { it.error })
            assertTrue("never said it was reconnecting", seen.any { it.reconnecting })
            assertTrue("took ${took}ms: the speaker that went was tried first", took < PROBE_TIMEOUT_MILLIS)
        } finally {
            local.disconnect()
        }
    }

    /**
     * The other side of passing the lost speaker over: where it is the only one — the office's
     * single One SL — and it comes straight back, it is the answer. Passed over every time, a
     * one-speaker household never reconnected at all.
     */
    @Test fun `a one-speaker household reconnects to the speaker it lost`() = runBlocking<Unit> {
        connected()
        household.disconnect()
        val local = seededWithDiscovery { listOf(fake.seed) }
        try {
            val seen = recording(local)

            fake.dropConnection(fake.id)
            withTimeout(5_000) { local.state.first { !it.connected } }
            withTimeout(5_000) { local.state.first { it.connected } }
            assertEquals("an error was shown on the way back", emptyList<String>(), seen.mapNotNull { it.error })
        } finally {
            local.disconnect()
        }
    }

    @Test fun `disconnect stops everything and does not reconnect`() = runBlocking<Unit> {
        connected()
        household.disconnect()
        assertTrue(household.state.value.groups.isEmpty())
        assertTrue(household.groupStates.value.isEmpty())

        // And nothing is trying to come back up. Asserted behaviourally rather than by
        // counting jobs: wait past the first backoff and check the player is left alone. Only once
        // every socket has closed: a command sent just before the disconnect can still be in flight
        // under load, and landing after the clear it read as a reconnect (PUNCH P-17).
        withTimeout(5_000) { while (fake.openSockets > 0) delay(20) }
        fake.clearHistory()
        delay(MIN_BACKOFF_MILLIS + 1_500)
        assertTrue(
            "disconnect() was followed by ${fake.received.size} commands — it reconnected",
            fake.received.isEmpty(),
        )
        assertTrue(!household.state.value.connected)
    }

    // ---------------------------------------------------------------- sleep timer

    /**
     * Set elsewhere — `x2rock sleep 15` was the case that found it — and seen here because
     * `sleepTimer:1` pushes. The capture's `PT0H15M0S` is fifteen minutes, and a cancel's
     * `active: false` clears it.
     */
    @Test fun `a sleep timer set and cancelled elsewhere is followed`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)

        fake.pushSleepTimer(groupId, active = true)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.sleepTimerEndsAt != null } }
        val left = household.groupState(groupId).sleepTimerLeftMillis()!!
        assertTrue("expected about 15 minutes, got $left", left in 14 * 60_000L..15 * 60_000L)

        fake.pushSleepTimer(groupId, active = false)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.sleepTimerEndsAt == null } }
    }

    /**
     * A report is what was left when it was sent. The same length set again later is a later
     * end — and a room looked at long after its report must not count from the look.
     */
    @Test fun `the same length set again later ends later`() = runBlocking<Unit> {
        connected()
        val groupId = fake.groupId(household)
        fake.pushSleepTimer(groupId, active = true)
        val first = withTimeout(5_000) { household.groupStates.first { it[groupId]?.sleepTimerEndsAt != null } }[groupId]!!.sleepTimerEndsAt!!
        delay(50)
        fake.pushSleepTimer(groupId, active = true)
        withTimeout(5_000) { household.groupStates.first { (it[groupId]?.sleepTimerEndsAt ?: 0) > first } }
    }

    /**
     * Not in Sonos's reference, so a firmware without it is plausible. A refusal there must not
     * cost the room its other subscriptions, or the room sits frozen with nothing to retry it.
     */
    @Test fun `a refused sleep timer subscription leaves the room subscribed`() = runBlocking<Unit> {
        fake.refuse("sleepTimer:1/subscribe", "ERROR_UNSUPPORTED_NAMESPACE")
        connected()
        val groupId = fake.groupId(household)
        fake.pushGroupVolume(groupId, volume = 23)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.volume?.volume == 23 } }
        // Once per group and no more: a group whose setup failed is retried with backoff, so a
        // refusal that failed the group would show here as repeated subscribes.
        delay(1_500)
        assertEquals(
            "a group was subscribed again, so its setup failed",
            household.state.value.groups.size,
            fake.commandsNamed("subscribe", "groupVolume:1"),
        )
    }

    @Test fun `ISO 8601 durations as the player sends them`() {
        assertEquals(15 * 60_000L, isoDurationMillis("PT0H15M0S"))
        assertEquals(90 * 60_000L, isoDurationMillis("PT1H30M0S"))
        assertEquals(42_500L, isoDurationMillis("PT42.5S"))
        assertEquals(null, isoDurationMillis("15:00"))
        assertEquals(null, isoDurationMillis("PT"))
    }
}
