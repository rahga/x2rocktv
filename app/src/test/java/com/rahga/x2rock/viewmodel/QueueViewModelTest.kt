package com.rahga.x2rock.viewmodel

import androidx.lifecycle.SavedStateHandle
import com.rahga.x2rock.lan.EMPTY_SOAP
import com.rahga.x2rock.lan.unknownAction
import com.rahga.x2rock.lan.FakePlayer
import com.rahga.x2rock.lan.connectTo
import com.rahga.x2rock.lan.soapAction
import com.rahga.x2rock.lan.soapFields
import com.rahga.x2rock.lan.PlayerAddressBook
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.lan.fakeHousehold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/** The queue screen's edits, against a UPnP fake serving a real ten-track queue. */
class QueueViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()


    private lateinit var fake: FakePlayer
    private lateinit var upnp: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var household: SonosHousehold
    private lateinit var viewModel: QueueViewModel
    private val actions = CopyOnWriteArrayList<String>()
    /** Every Browse's RequestedCount: "1" is the version check, anything else a full read. */
    private val browses = CopyOnWriteArrayList<String>()
    /** One per read of the whole queue, which is two Browse pages of this capture. */
    private val loads = CopyOnWriteArrayList<Unit>()
    /** What the fake reports as the queue's UpdateID; the capture says 58. */
    @Volatile private var updateId = "58"
    /** The slot each Seek went to. */
    private val seeks = CopyOnWriteArrayList<String>()
    /** The UpdateID each edit quoted. */
    private val editVersions = CopyOnWriteArrayList<String>()
    /** Refuse every edit as made against a queue that has changed: UPnP 1028. */
    @Volatile private var refuseEdits = false
    /** Serve slot 1 as a different track, as if an edit elsewhere had moved one into it. */
    @Volatile private var slotOneReplaced = false
    @Volatile private var fromQueue = true
    @Volatile private var playingSlot = 1
    /** Serve slot 5 under slot 1's title: one name twice in the queue, as a song queued twice is. */
    @Volatile private var nameTwice = false


    @Before fun setUp() {
        fake = FakePlayer().also { it.start() }
        upnp = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val action = soapAction(request)
                    val body = request.body.readUtf8()
                    actions += action
                    if (action == "Seek") seeks += soapFields(body)["Target"].orEmpty()
                    if (action == "ReorderTracksInQueue" || action == "RemoveTrackFromQueue") {
                        editVersions += soapFields(body)["UpdateID"].orEmpty()
                        if (refuseEdits) return MockResponse().setResponseCode(500).setBody(
                            "<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>1028</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
                        )
                    }
                    return when (action) {
                        "Browse" -> {
                            browses += Regex("<RequestedCount>(\\d+)<").find(body)!!.groupValues[1]
                            if ("<StartingIndex>0<" in body) loads += Unit
                            MockResponse().setBody(
                                FakePlayer.fixtureText(if ("<StartingIndex>0<" in body) "Browse.queue.page1.xml" else "Browse.queue.page2.xml")
                                    .replace("<UpdateID>58</UpdateID>", "<UpdateID>$updateId</UpdateID>")
                                    .let { if (slotOneReplaced) it.replaceFirst("Cómo Me Quieres", "Somebody Else") else it }
                                    .let { if (nameTwice) it.replace("Cómo Te Quiero", "Cómo Me Quieres") else it }
                            )
                        }
                        "GetMediaInfo" -> MockResponse().setBody("<s:Envelope><s:Body><u:GetMediaInfoResponse><CurrentURI>${if (fromQueue) "x-rincon-queue:X#0" else "http://radio.example/stream"}</CurrentURI></u:GetMediaInfoResponse></s:Body></s:Envelope>")
                        // The captured reply, at the slot a test says is playing.
                        "GetPositionInfo" -> MockResponse().setBody(
                            FakePlayer.fixtureText("GetPositionInfo.tidal.xml").replace("<Track>1</Track>", "<Track>$playingSlot</Track>")
                        )
                        // The edits this test sends, accepted with nothing to say unless refused above.
                        "ReorderTracksInQueue", "RemoveTrackFromQueue", "RemoveAllTracksFromQueue", "Seek", "Play" ->
                            MockResponse().setBody(EMPTY_SOAP)
                        "SaveQueue" -> MockResponse().setBody("<s:Envelope><s:Body><u:SaveQueueResponse><AssignedObjectID>SQ:11</AssignedObjectID></u:SaveQueueResponse></s:Body></s:Envelope>")
                        else -> unknownAction()
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        scope = CoroutineScope(SupervisorJob())
        val book = PlayerAddressBook()
        household = fakeHousehold(fake, scope, addressBook = book, upnpPort = upnp.port)
        runBlocking {
            household.connectTo(fake)
        }
        val groupId = fake.groupId(household)
        viewModel = QueueViewModel(household, SavedStateHandle(mapOf("groupId" to groupId)))
        runBlocking { withTimeout(5_000) { viewModel.uiState.first { it is QueueViewModel.UiState.Success } } }
        actions.clear()
        browses.clear()
    }

    private val groupId get() = fake.groupId(household)
    private fun fullReads() = browses.count { it != "1" }

    // ---------------------------------------------------------------- freshness

    /** Another controller mid-edit, or a slow speaker: the list on screen is this room's still, and stays. */
    @Test fun `a re-read that fails leaves the queue on screen`() = runBlocking<Unit> {
        val before = viewModel.uiState.value
        upnp.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = unknownAction()
        }
        fake.pushPlaybackStatus(groupId, queueVersion = "9")
        withTimeout(5_000) { viewModel.notice.first { it != null } }
        assertEquals((before as QueueViewModel.UiState.Success).entries, (viewModel.uiState.value as? QueueViewModel.UiState.Success)?.entries)
    }

    /** A playback event at the version already shown costs nothing: no browse at all. */
    @Test fun `a playback event at the same queue version reads nothing`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)
        browses.clear()
        fake.pushFixture("playbackStatus", groupId)
        delay(500)
        assertEquals(0, browses.size)
    }

    /**
     * Opened before the room had said which version its queue is at — early in a session, or
     * on a room whose status has not arrived. The list on screen was read at no known version,
     * so the first one to arrive must read it again: it may carry an edit the list lacks.
     */
    @Test fun `the first queue version after an unknown one reads the queue again`() = runBlocking<Unit> {
        assertEquals(null, household.groupStates.value[groupId]?.queueVersion)
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { while (fullReads() == 0) delay(20) }
    }

    /** Opened at a known version: that version arriving again is no change. */
    @Test fun `a queue opened at a known version does not read it again for that version`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)
        // What reading the queue once costs, so the count below is opening and nothing more.
        browses.clear()
        viewModel.reload()
        delay(500)
        val oneRead = fullReads()

        browses.clear()
        val reopened = QueueViewModel(household, SavedStateHandle(mapOf("groupId" to groupId)))
        withTimeout(5_000) { reopened.uiState.first { it is QueueViewModel.UiState.Success } }
        fake.pushFixture("playbackStatus", groupId)
        delay(500)
        assertEquals("opening read the queue more than once", oneRead, fullReads())
    }

    @Test fun `a new queue version reads the queue again`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)
        val before = fullReads()
        fake.pushPlaybackStatus(groupId, queueVersion = "9")
        withTimeout(5_000) { while (fullReads() == before) delay(20) }
    }

    @After fun tearDown() {
        household.disconnect()
        scope.cancel()
        fake.shutdown()
        upnp.shutdown()
    }

    /** A queue cannot be got back, so one press only arms it. */
    /** The watcher re-reads on the pushed version; a second read from the edit itself was waste. */
    @Test fun `an edit with the version known reads the queue once`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)
        loads.clear()
        viewModel.moveDown(1)
        withTimeout(5_000) { while ("ReorderTracksInQueue" !in actions) delay(20) }
        fake.pushPlaybackStatus(groupId, queueVersion = "9")
        withTimeout(5_000) { while (loads.isEmpty()) delay(20) }
        delay(500)
        assertEquals(1, loads.size)
    }

    /**
     * A menu opened on a track, then the queue changed under it — another controller removed an
     * earlier track, so every slot moved up one. Remove pressed in that menu must not reach the slot,
     * which now holds the next track: refused, and the viewer asked to choose again (P-41).
     */
    @Test fun `an edit from a menu opened before the queue changed is refused`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)
        val openedAt = viewModel.queueVersion
        updateId = "60"
        fake.pushPlaybackStatus(groupId, queueVersion = "9")
        withTimeout(5_000) { while (viewModel.queueVersion == openedAt) delay(20) }
        actions.clear()

        viewModel.removeItem(2, openedAt)

        val said = withTimeout(5_000) { viewModel.notice.first { it != null } }!!
        assertTrue(said, said.startsWith("The queue changed"))
        delay(300)
        assertTrue("an edit went out: $actions", actions.none { it == "RemoveTrackFromQueue" || it == "ReorderTracksInQueue" })
    }

    /** Refused as stale (1028): the list must show what the queue moved to. */
    @Test fun `a refused edit re-reads the queue and says so`() = runBlocking<Unit> {
        refuseEdits = true
        loads.clear()
        viewModel.moveDown(1)
        withTimeout(5_000) { while (loads.isEmpty()) delay(20) }
        val said = withTimeout(5_000) { viewModel.notice.first { it != null } }
        // In words, not as the HTTP fault: on a station only the player knew the queue had moved.
        assertTrue("$said", "choose the track again" in "$said")
        delay(300)
        assertEquals(1, loads.size)
    }

    /** The version the list on screen was read at, not one fetched fresh, so stale is possible. */
    @Test fun `an edit quotes the version the list was read at`() = runBlocking<Unit> {
        viewModel.moveDown(1)
        withTimeout(5_000) { while (editVersions.isEmpty()) delay(20) }
        assertEquals(listOf("58"), editVersions.toList())
    }

    /**
     * Two presses close together: the second waits for the first to land and the list to be read
     * again, then quotes the version after it. They used to go out together on one version, and the
     * player refused the second as stale (1028).
     */
    @Test fun `a second edit waits for the first and quotes the version after it`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)

        viewModel.moveDown(1)
        viewModel.moveDown(3)
        withTimeout(5_000) { while (editVersions.isEmpty()) delay(20) }
        delay(300)
        assertEquals("the second went out before the first had landed", 1, editVersions.size)

        // The first lands: the player moves the version, and the list is read at the new one.
        updateId = "59"
        fake.pushPlaybackStatus(groupId, queueVersion = "9")
        withTimeout(5_000) { while (editVersions.size < 2) delay(20) }
        assertEquals(listOf("58", "59"), editVersions.toList())
    }

    /**
     * A queued edit checks its slot still holds the track that was pressed: slot numbers shift when
     * a row above goes. Sent anyway, with the fresh version it now quotes, the player would accept it
     * and edit whatever had moved into the slot.
     */
    @Test fun `a queued edit whose track has moved is not sent`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.queueVersion == "8" } }
        delay(300)

        viewModel.moveDown(3)
        viewModel.moveDown(1)
        withTimeout(5_000) { while (editVersions.isEmpty()) delay(20) }

        // The first lands and the list is read again with another track in slot 1.
        slotOneReplaced = true
        updateId = "59"
        fake.pushPlaybackStatus(groupId, queueVersion = "9")
        val notice = withTimeout(5_000) { viewModel.notice.first { it != null } }
        delay(300)
        assertEquals("only the first edit was sent", 1, editVersions.size)
        assertTrue(notice!!, "changed" in notice)
    }

    // ---------------------------------------------------------------- playing a row (P-57)

    @Test fun `a row plays its own slot while the queue is unchanged`() = runBlocking<Unit> {
        viewModel.playItem(3)
        withTimeout(5_000) { while (seeks.isEmpty()) delay(20) }
        assertEquals(listOf("3"), seeks)
    }

    /**
     * The list on screen went stale: another controller put a different track in slot 1, and
     * nothing said so (P-29). The press is for the track shown, which the queue no longer has.
     */
    @Test fun `a row whose track has gone from the queue plays nothing and says so`() = runBlocking<Unit> {
        slotOneReplaced = true
        updateId = "59"
        viewModel.playItem(1)
        withTimeout(5_000) { viewModel.notice.first { it != null } }
        assertEquals("That track is no longer in the queue", viewModel.notice.value)
        assertEquals("nothing played in its place", emptyList<String>(), seeks)
        withTimeout(5_000) {
            viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.entries?.first()?.item?.track?.name == "Somebody Else" }
        }
    }

    @Test fun `clear needs a second press`() = runBlocking<Unit> {
        viewModel.clearQueue()
        assertTrue(viewModel.clearArmed.value)
        delay(300)
        assertEquals(0, actions.count { it == "RemoveAllTracksFromQueue" })
        viewModel.clearQueue()
        withTimeout(5_000) { while ("RemoveAllTracksFromQueue" !in actions) delay(20) }
    }

    @Test fun `the first track has nowhere to move up to`() = runBlocking<Unit> {
        viewModel.moveUp(1)
        delay(300)
        assertEquals(0, actions.count { it == "ReorderTracksInQueue" })
        viewModel.moveDown(1)
        withTimeout(5_000) { while ("ReorderTracksInQueue" !in actions) delay(20) }
    }

    @Test fun `a saved queue says what it was saved as`() = runBlocking<Unit> {
        viewModel.saveAsPlaylist()
        val notice = withTimeout(5_000) { viewModel.notice.first { it != null } }!!
        assertTrue(notice, notice.startsWith("Saved as \""))
    }

    @Test fun `an older queue read finishing last does not roll the list back`() = runBlocking<Unit> {
        val oldAtRead = java.util.concurrent.CountDownLatch(1)
        val releaseOld = java.util.concurrent.CountDownLatch(1)
        val pages = java.util.concurrent.atomic.AtomicInteger()
        val oldTitle = "Cómo Me Quieres"
        val newTitle = "A later queue snapshot"
        upnp.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (soapAction(request) != "Browse") return unknownAction()
                val body = request.body.readUtf8()
                val fixture = if ("<StartingIndex>0<" in body) "Browse.queue.page1.xml" else "Browse.queue.page2.xml"
                val answer = FakePlayer.fixtureText(fixture)
                    .replace("<UpdateID>58</UpdateID>", "<UpdateID>$updateId</UpdateID>")
                    .let { if (slotOneReplaced) it.replaceFirst(oldTitle, newTitle) else it }
                // Hold the old read's final page, with its original version and titles.
                if (pages.incrementAndGet() == 2) {
                    oldAtRead.countDown()
                    check(releaseOld.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                return MockResponse().setBody(answer)
            }
        }
        try {
            viewModel.reload()
            assertTrue(oldAtRead.await(3, java.util.concurrent.TimeUnit.SECONDS))
            slotOneReplaced = true
            updateId = "59"
            viewModel.reload()
            withTimeout(5_000) { viewModel.uiState.first {
                (it as? QueueViewModel.UiState.Success)?.entries?.firstOrNull()?.item?.track?.name == newTitle
            } }
            releaseOld.countDown()
            kotlinx.coroutines.withTimeoutOrNull(1_000) { viewModel.uiState.first {
                (it as? QueueViewModel.UiState.Success)?.entries?.firstOrNull()?.item?.track?.name == oldTitle
            } }
            val current = viewModel.uiState.value as QueueViewModel.UiState.Success
            assertEquals("the request started earlier published last and rolled back the queue", newTitle,
                current.entries.first().item.track!!.name)
        } finally {
            releaseOld.countDown()
        }
    }

    @Test fun `queue pages at different versions are not joined into one list`() = runBlocking<Unit> {
        val pages = java.util.concurrent.atomic.AtomicInteger()
        upnp.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (soapAction(request) != "Browse") return unknownAction()
                pages.incrementAndGet()
                val first = "<StartingIndex>0<" in request.body.readUtf8()
                val fixture = if (first) "Browse.queue.page1.xml" else "Browse.queue.page2.xml"
                val version = if (first) "58" else "59"
                return MockResponse().setBody(FakePlayer.fixtureText(fixture)
                    .replace("<UpdateID>58</UpdateID>", "<UpdateID>$version</UpdateID>"))
            }
        }
        val answer = runCatching { household.queue(groupId) }
        assertTrue("test did not reach the second page", pages.get() >= 2)
        assertTrue("mixed pages were accepted under the first page's UpdateID: ${answer.getOrNull()?.updateId}",
            answer.isFailure)
    }

    @Test fun `the current track follows metadata without a queue edit`() = runBlocking<Unit> {
        fake.pushFixture("playbackStatus", groupId)
        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.metadataSeen == true && it[groupId]?.queueVersion == "8" } }
        viewModel.reload()
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.currentTrackName == "Ironic (2015 remaster)" } }
        // Two reads, the version's and the reload's, of two pages each. Whichever published, the other
        // may still have a page out, which was counted against the track change (P-132).
        withTimeout(5_000) { while (fullReads() < 4) delay(20) }
        val readsBefore = fullReads()
        fake.push("playbackMetadata:1", "metadataStatus", FakePlayer.fixtureText("event.metadataStatus.json").replace("Ironic (2015 remaster)", "Next queue track"), groupId)
        withTimeout(5_000) { household.groupStates.first { it[groupId]?.track?.name == "Next queue track" } }
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.currentTrackName == "Next queue track" } }
        assertEquals("a track change should not browse the queue", readsBefore, fullReads())
    }

    /**
     * One name twice in the queue: both rows were marked "Now playing" and the screen opened on the
     * first, whichever played. The player's slot decides (P-63). Slot 5 of the captured page renamed.
     */
    @Test fun `of two tracks of one name, the slot playing is the one marked`() = runBlocking<Unit> {
        nameTwice = true
        playingSlot = 5
        viewModel.reload()
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.entries?.count { e -> e.item.track?.name == "Cómo Me Quieres" } == 2 } }
        fake.push("playbackMetadata:1", "metadataStatus", FakePlayer.fixtureText("event.metadataStatus.json").replace("Ironic (2015 remaster)", "Cómo Me Quieres"), groupId)
        // The slot read before this test moved it names the same title, until the track change's read lands.
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.currentSlot == 5 } }
    }

    /** A slot read for the track before still names it: until it is read again, the name decides. */
    @Test fun `a slot that no longer holds the track playing is not marked`() {
        val entries = queueEntries(listOf(
            com.rahga.x2rock.model.QueueItem("1", com.rahga.x2rock.model.Track("A", null, null, null)),
            com.rahga.x2rock.model.QueueItem("2", com.rahga.x2rock.model.Track("B", null, null, null)),
        ))
        assertEquals(2, currentSlotIn(entries, 2, "B"))
        assertEquals(null, currentSlotIn(entries, 1, "B"))
    }

    @Test fun `a source change updates in use without browsing the queue`() = runBlocking<Unit> {
        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.currentTrackName != null } }
        val readsBefore = fullReads()
        fromQueue = false
        fake.pushFixture("radioMetadataStatus", groupId)
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.inUse == false } }
        assertEquals(null, (viewModel.uiState.value as QueueViewModel.UiState.Success).currentTrackName)
        fromQueue = true
        fake.pushFixture("metadataStatus", groupId)
        withTimeout(5_000) { viewModel.uiState.first { (it as? QueueViewModel.UiState.Success)?.let { it.inUse && it.currentTrackName != null } == true } }
        assertEquals("source changes must not browse the queue", readsBefore, fullReads())
        val mediaReads = actions.count { it == "GetMediaInfo" }
        fake.pushGroupVolume(groupId, volume = 17)
        fake.pushPlaybackStatus(groupId, "PLAYBACK_STATE_PLAYING")
        delay(300)
        assertEquals("volume and playback ticks must not recheck the source", mediaReads, actions.count { it == "GetMediaInfo" })
    }
}
