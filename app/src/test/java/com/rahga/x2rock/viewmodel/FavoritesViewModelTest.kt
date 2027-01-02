package com.rahga.x2rock.viewmodel

import androidx.lifecycle.SavedStateHandle
import com.rahga.x2rock.lan.FakePlayer
import com.rahga.x2rock.lan.connectTo
import com.rahga.x2rock.lan.PlayerAddressBook
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.lan.fakeHousehold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.rahga.x2rock.store.PendingRoomDeepLink
import com.rahga.x2rock.store.Preset
import com.rahga.x2rock.store.PresetStore
import org.junit.After
import com.rahga.x2rock.model.PlaybackStates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class FavoritesViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()


    private lateinit var fake: FakePlayer
    private lateinit var scope: CoroutineScope
    private lateinit var household: SonosHousehold
    private lateinit var viewModel: FavoritesViewModel
    private lateinit var presets: PresetStore
    private val roomLink = PendingRoomDeepLink()

    @Before fun setUp() = runBlocking {
        fake = FakePlayer().also { it.start() }
        scope = CoroutineScope(SupervisorJob())
        val book = PlayerAddressBook()
        household = fakeHousehold(fake, scope, addressBook = book)
        household.connectTo(fake, 10_000)
        val groupId = fake.groupId(household)
        presets = PresetStore(FakePreferences())
        viewModel = FavoritesViewModel(household, SavedStateHandle(mapOf("groupId" to groupId)), presets, roomLink)
    }

    @After fun tearDown() {
        household.disconnect()
        scope.cancel()
        fake.shutdown()
    }

    /** P-98: a stopped room's favourite read "Now playing" in Browse, though it could not play. */
    @Test fun `the loaded favourite is marked by what the room is doing`() {
        assertEquals("Now playing", favoriteMark(PlaybackStates.PLAYING))
        assertEquals("Now playing", favoriteMark(PlaybackStates.BUFFERING))
        assertEquals("Paused", favoriteMark(PlaybackStates.PAUSED))
        assertEquals(null, favoriteMark(PlaybackStates.IDLE))
        assertEquals(null, favoriteMark(null))
    }

    /**
     * Two real favourites and one derived shell — a real album with its service and type
     * stripped, which is what a removed service leaves. Only the shell goes.
     */
    @Test fun `a favourite the household can no longer play is not listed`() = runBlocking<Unit> {
        val state = withTimeout(5_000) {
            viewModel.uiState.first { it is FavoritesViewModel.UiState.Success } as FavoritesViewModel.UiState.Success
        }
        assertEquals(listOf("Love Songs Radio", "Ryo Fukui in New York"), state.items.map { it.name })
    }

    /** P-141: one saved on a service's page was missing on the way back, until Browse was opened afresh. */
    @Test fun `a favourite saved elsewhere is listed on the way back, without emptying the list`() = runBlocking<Unit> {
        val whole = fake.favorites
        fake.favorites = whole.deepCopy().apply { getAsJsonArray("items").removeAll { it.asJsonObject.get("name").asString == "Love Songs Radio" } }
        viewModel.reload()
        fun names() = (viewModel.uiState.value as? FavoritesViewModel.UiState.Success)?.items?.map { it.name }
        withTimeout(5_000) { viewModel.uiState.first { names() == listOf("Ryo Fukui in New York") } }

        val seen = java.util.concurrent.CopyOnWriteArrayList<FavoritesViewModel.UiState>()
        val watching = scope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { viewModel.uiState.collect { seen += it } }
        fake.favorites = whole
        viewModel.refresh()
        withTimeout(5_000) { viewModel.uiState.first { names() == listOf("Love Songs Radio", "Ryo Fukui in New York") } }
        watching.cancel()
        assertTrue("the list was emptied: $seen", seen.all { it is FavoritesViewModel.UiState.Success })
    }

    /** A return to the screen that cannot be answered costs the viewer nothing. */
    @Test fun `a refresh that fails leaves the list`() = runBlocking<Unit> {
        val before = withTimeout(5_000) { viewModel.uiState.first { it is FavoritesViewModel.UiState.Success } }
        fake.refuse("getFavorites")
        fake.clearHistory()
        viewModel.refresh()
        fake.awaitCommand(5_000) { it.get("command")?.asString == "getFavorites" }
        kotlinx.coroutines.delay(300)
        assertEquals(before, viewModel.uiState.value)
    }

    /** Nor may one part of it: a playlists or history read that timed out took its whole section away. */
    @Test fun `a refresh keeps the parts it could not read`() = runBlocking<Unit> {
        val before = withTimeout(5_000) { viewModel.uiState.first { it is FavoritesViewModel.UiState.Success } } as FavoritesViewModel.UiState.Success
        assertTrue(before.playlists.isNotEmpty() && before.recent.isNotEmpty())
        fake.refuse("getPlaylists")
        fake.refuse("getHistory")
        fake.favorites = fake.favorites.deepCopy().apply { getAsJsonArray("items").removeAll { it.asJsonObject.get("name").asString == "Love Songs Radio" } }
        viewModel.refresh()
        val after = withTimeout(5_000) { viewModel.uiState.first { (it as? FavoritesViewModel.UiState.Success)?.items?.size == 1 } } as FavoritesViewModel.UiState.Success
        assertEquals(before.playlists, after.playlists)
        assertEquals(before.recent, after.recent)
    }

    @Test fun `playlists are listed after the favourites`() = runBlocking<Unit> {
        val state = withTimeout(5_000) {
            viewModel.uiState.first { it is FavoritesViewModel.UiState.Success } as FavoritesViewModel.UiState.Success
        }
        assertEquals(listOf("x2rock capture"), state.playlists.map { it.name })
    }

    /** The office One SL's history: eight entries, two of them streams that share a name. */
    @Test fun `recently played is listed, each stream its own row`() = runBlocking<Unit> {
        val state = withTimeout(5_000) {
            viewModel.uiState.first { it is FavoritesViewModel.UiState.Success } as FavoritesViewModel.UiState.Success
        }
        assertEquals(8, state.recent.size)
        assertEquals(2, state.recent.count { it.name == "The Main Mix" })
        assertEquals("Mellow Mix", state.recent.first().name)
    }

    /** With Personalization off the household refuses the read, and the screen says why. */
    @Test fun `history switched off is said, not shown as nothing`() = runBlocking<Unit> {
        fake.refuse("getHistory", "ERROR_DISALLOWED_BY_POLICY")
        viewModel.reload()
        val state = withTimeout(5_000) {
            viewModel.uiState.first { (it as? FavoritesViewModel.UiState.Success)?.recentNote != null } as FavoritesViewModel.UiState.Success
        }
        assertEquals(HISTORY_OFF, state.recentNote)
        assertTrue(state.recent.isEmpty())
    }

    @Test fun `a playlist that fails to load stays on the list and says why`() = runBlocking<Unit> {
        fake.refuse("loadPlaylist")
        var wentBack = false
        viewModel.loadPlaylist("6") { wentBack = true }
        val notice = withTimeout(5_000) { viewModel.notice.first { it != null } }
        assertEquals("Couldn't play that playlist: ERROR_COMMAND_FAILED", notice)
        assertFalse(wentBack)
    }

    /**
     * A favourite that would not load used to send the viewer back to the room anyway, with
     * nothing playing and no word why. Now the list stays, and says.
     */
    @Test fun `a favourite that fails to load stays on the list and says why`() = runBlocking<Unit> {
        fake.refuse("loadFavorite")
        var wentBack = false
        viewModel.loadFavorite("7") { wentBack = true }
        val notice = withTimeout(5_000) { viewModel.notice.first { it != null } }
        assertEquals("Couldn't play that favourite: ERROR_COMMAND_FAILED", notice)
        assertFalse("a failed load must not leave the list", wentBack)
    }

    /**
     * Levels before music, so nothing starts loud; then the favourite into the group the rooms now
     * form; then to that room. One room already alone needs no regroup, so this is the order alone.
     */
    @Test fun `a preset sets its levels before it starts its favourite`() = runBlocking<Unit> {
        val leader = fake.id
        val preset = Preset("p", "Kitchen · Love Songs Radio", listOf(leader), mapOf(leader to 12), "84")
        presets.add(preset)
        fake.clearHistory()
        var done = false

        viewModel.applyPreset(preset) { done = true }

        // In sequence: had the favourite gone first, waiting for the level would consume it and the
        // wait for the favourite after would find nothing.
        fake.awaitCommand("setVolume", 5_000)
        fake.awaitCommand("loadFavorite", 5_000)
        assertEquals(12, fake.lastCommandBody("setVolume")!!.get("volume").asInt)
        assertEquals("84", fake.lastCommandBody("loadFavorite")!!.get("favoriteId").asString)
        withTimeout(5_000) { while (!done) kotlinx.coroutines.delay(20) }
        assertEquals("then to the room it forms", leader, roomLink.request.value?.roomId)
        // Selected, not shown: going there is the Stay pin's to say, through `onDone` (2026-10-23).
        assertFalse("the room link went there itself, past the pin", roomLink.request.value!!.navigate)
    }

    /** Menu twice: the first press only arms, so one stray press never loses a preset. */
    @Test fun `a preset is deleted on the second press, not the first`() {
        val preset = Preset("p", "Kitchen", listOf(fake.id), emptyMap())
        presets.add(preset)
        viewModel.deletePreset(preset)
        assertEquals(1, presets.presets.value.size)
        viewModel.deletePreset(preset)
        assertEquals(0, presets.presets.value.size)
    }

    /**
     * A joining room plays the group's music the moment it joins, at whatever level it was left on —
     * so a preset sets every level before it regroups. Waiting in sequence proves the order: had the
     * regroup gone first, waiting for both levels would have consumed it.
     */
    @Test fun `a preset sets levels before it regroups`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        val preset = Preset("p2", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12, guest to 8))
        fake.clearHistory()

        viewModel.applyPreset(preset) {}

        fake.awaitCommand("setVolume", 5_000)
        fake.awaitCommand("setVolume", 5_000)
        val regroup = fake.awaitCommand("modifyGroupMembers", 5_000)
        assertEquals(groups.first { it.name == "Kitchen" }.id, regroup.get("groupId").asString)
        fake.pushTopology(com.rahga.x2rock.lan.FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
    }

    /** Browse built in a store of its own, so a test can leave it as Back does: the store cleared. */
    private fun browseInStore(store: androidx.lifecycle.ViewModelStore, shared: SharedNotice): FavoritesViewModel =
        androidx.lifecycle.ViewModelProvider.create(store, object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: kotlin.reflect.KClass<T>, extras: androidx.lifecycle.viewmodel.CreationExtras): T =
                FavoritesViewModel(household, SavedStateHandle(mapOf("groupId" to fake.groupId(household))), presets, roomLink, shared) as T
        })[FavoritesViewModel::class]

    /**
     * Back while a preset was "Starting…" cancelled it wherever it stood — here the rooms asked to
     * group and the favourite never sent — and said nothing (P-70). It runs on the application's
     * scope now, so leaving Browse leaves it to finish.
     */
    @Test fun `a preset left by Back mid-way still finishes`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        val store = androidx.lifecycle.ViewModelStore()
        val browse = browseInStore(store, SharedNotice(scope))
        fake.clearHistory()

        browse.applyPreset(Preset("p6", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12, guest to 8), "84")) {}
        fake.awaitCommand("modifyGroupMembers", 10_000)
        store.clear()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))

        fake.awaitCommand("loadFavorite", 10_000)
        assertEquals("84", fake.lastCommandBody("loadFavorite")!!.get("favoriteId").asString)
        withTimeout(5_000) { roomLink.request.first { it?.roomId == kitchen } }
    }

    /**
     * With the Stay pin held the viewer is still in Browse once a preset has started, and the shared
     * player has moved to the room it formed. Browse's own presses went on to the room it was opened
     * from, under a header naming the new one (P-100).
     */
    @Test fun `once a preset has started, Browse plays into the room it formed`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        assertTrue("opened on another room", kitchen !in groups.first { it.id == viewModel.route.groupId }.playerIds)
        var done = false

        viewModel.applyPreset(Preset("p8", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12, guest to 8), "84")) { done = true }
        fake.awaitCommand("modifyGroupMembers", 10_000)
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))
        withTimeout(10_000) { while (!done) kotlinx.coroutines.delay(50) }

        val formed = household.state.value.groups.first { kitchen in it.playerIds }
        assertEquals(formed.id, viewModel.route.groupId)
    }

    /** And one that fails once Browse has gone says so on the shared line, which the room's pane draws. */
    @Test fun `a preset left by Back that then fails says so on the shared line`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        val store = androidx.lifecycle.ViewModelStore()
        val shared = SharedNotice(scope)
        val browse = browseInStore(store, shared)
        fake.refuse("loadFavorite")
        fake.clearHistory()

        browse.applyPreset(Preset("p7", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12, guest to 8), "84")) {}
        fake.awaitCommand("modifyGroupMembers", 10_000)
        store.clear()
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))

        assertEquals(
            "Couldn't start Kitchen + Guest TV: ERROR_COMMAND_FAILED",
            withTimeout(10_000) { shared.text.first { it != null } },
        )
    }

    /**
     * While Browse lives, a preset's failure is Browse's to say, and said only there: posted on the
     * shared line as well, it was said twice, once more on the way back to the pane (P-125).
     */
    @Test fun `a preset failing while Browse is in front is said once, by Browse`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        val store = androidx.lifecycle.ViewModelStore()
        val shared = SharedNotice(scope)
        val browse = browseInStore(store, shared)
        fake.refuse("loadFavorite")

        browse.applyPreset(Preset("p9", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12, guest to 8), "84")) {}
        fake.awaitCommand("modifyGroupMembers", 10_000)
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Kitchen", memberRoom = "Guest TV"))

        assertEquals("Couldn't start Kitchen + Guest TV: ERROR_COMMAND_FAILED", withTimeout(10_000) { browse.notice.first { it != null } })
        kotlinx.coroutines.delay(300)
        assertNull("said on the shared line too", shared.text.value)
        store.clear()
    }

    /** A speaker whose level was refused is left out of the regroup, and the notice names it (P-40). */
    @Test fun `a preset leaves out a speaker whose volume was refused`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        val preset = Preset("p3", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12, guest to 8), "84")
        fake.refuseFor("setVolume", guest)
        fake.clearHistory()
        var done = false

        viewModel.applyPreset(preset) { done = true }

        fake.awaitCommand("loadFavorite", 10_000)
        withTimeout(5_000) { while (!done) kotlinx.coroutines.delay(20) }
        assertEquals("Guest TV was regrouped", 0, fake.commandsNamed("modifyGroupMembers"))
        // Carried to the home screen, where the preset goes: this screen and its notice are left behind.
        val said = roomLink.request.value?.notice!!
        assertTrue(said, said.startsWith("Left out Guest TV"))
    }

    /** Every speaker refused: nothing regroups and nothing starts, and it says why. */
    @Test fun `a preset whose every level is refused starts nothing`() = runBlocking<Unit> {
        val leader = fake.id
        val preset = Preset("p4", "Kitchen", listOf(leader), mapOf(leader to 12), "84")
        fake.refuseFor("setVolume", leader)
        fake.clearHistory()
        var done = false

        viewModel.applyPreset(preset) { done = true }

        val said = withTimeout(10_000) { viewModel.notice.first { it != null } }!!
        assertTrue(said, said.contains("couldn't set the volume in"))
        assertEquals(0, fake.commandsNamed("loadFavorite"))
        assertFalse("a failed start must not leave the list", done)
    }

    /** An adjustable speaker the preset holds no level for is left out rather than joined at an unknown level. */
    @Test fun `a preset leaves out an adjustable speaker it has no level for`() = runBlocking<Unit> {
        val groups = household.state.value.groups
        val kitchen = groups.first { it.name == "Kitchen" }.coordinatorId
        val guest = groups.first { it.name == "Guest TV" }.coordinatorId
        val preset = Preset("p5", "Kitchen + Guest TV", listOf(kitchen, guest), mapOf(kitchen to 12), "84")
        fake.clearHistory()

        viewModel.applyPreset(preset) {}

        fake.awaitCommand("loadFavorite", 10_000)
        assertEquals(0, fake.commandsNamed("modifyGroupMembers"))
        withTimeout(5_000) { roomLink.request.first { it != null } }
        val said = roomLink.request.value?.notice!!
        assertTrue(said, said.startsWith("Left out Guest TV"))
    }

    @Test fun `Browse opened before a regroup still plays into the same room`() = runBlocking<Unit> {
        val original = household.state.value.groups.first { it.id == viewModel.route.groupId }
        val member = household.state.value.groups.first { it.id != original.id }
        val topology = FakePlayer.groupedTopology(original.name, member.name)
        fake.pushTopology(topology)
        withTimeout(5_000) { household.state.first { s -> s.groups.none { it.id == original.id } } }
        val changed = household.state.value.groups.first { original.coordinatorId in it.playerIds }
        assertTrue("fixture must replace the target group id", original.id != changed.id)
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        viewModel.loadFavorite("1") { finished.complete(Unit) }
        kotlinx.coroutines.withTimeoutOrNull(1_000) { finished.await() }
        assertTrue("saved target became invalid after regroup: ${viewModel.notice.value}", finished.isCompleted)
        assertEquals(changed.id, fake.awaitCommand("loadFavorite").get("groupId").asString)
    }

}
