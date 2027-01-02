package com.rahga.x2rock

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import androidx.activity.ComponentActivity
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rahga.x2rock.lan.FakePlayer
import com.rahga.x2rock.lan.SonosHousehold
import com.rahga.x2rock.lan.connectTo
import com.rahga.x2rock.lan.fakeHousehold
import com.rahga.x2rock.store.BetaFeatures
import com.rahga.x2rock.store.PendingRoomDeepLink
import com.rahga.x2rock.store.PresetStore
import com.rahga.x2rock.store.RoomPreferencesStore
import com.rahga.x2rock.store.ThemeStore
import com.rahga.x2rock.ui.PlayerFollowsHome
import com.rahga.x2rock.ui.screens.HomeScreen
import com.rahga.x2rock.ui.screens.QueueScreen
import com.rahga.x2rock.ui.theme.X2RockTheme
import com.rahga.x2rock.viewmodel.HomeViewModel
import com.rahga.x2rock.viewmodel.PlayerViewModel
import com.rahga.x2rock.viewmodel.QueueViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The focus paths in [HomeScreen] that have caused most of the month's regressions, on a device,
 * against the fake household the unit tests use: a TLS player in this process, replaying captured
 * payloads. Run on the emulator (`ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest`),
 * never on the household's TVs — the run installs and removes its own APKs.
 *
 * Keys go through Compose's focus system as the remote's would. The view models are built by hand
 * over the fake, as the JVM tests build them; nothing here needs Hilt.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class FocusChoreographyTest {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var fake: FakePlayer
    private lateinit var scope: CoroutineScope
    private lateinit var household: SonosHousehold
    private lateinit var home: HomeViewModel
    private lateinit var player: PlayerViewModel

    private val prefs = TestPreferences()

    @Before fun setUp() = runBlocking {
        compose.activity.useDpadInput()
        fake = FakePlayer().also { it.start() }
        scope = CoroutineScope(SupervisorJob())
        household = fakeHousehold(fake, scope)
        household.connectTo(fake, 10_000)
        // Every room playing the captured album, so each pane is the music pane with a transport.
        household.state.value.groups.forEach { group ->
            fake.pushFixture("metadataStatus", group.id)
            fake.pushFixture("playbackStatus", group.id)
        }
        buildViewModels()
    }

    private fun buildViewModels() {
        home = HomeViewModel(household, ThemeStore(prefs), RoomPreferencesStore(prefs), NoChannelSync, PendingRoomDeepLink(), PresetStore(prefs), BetaFeatures(prefs), com.rahga.x2rock.store.AppleMusicSetting(prefs, household))
        player = PlayerViewModel(household, SilentNowPlaying, testClock)
    }

    @After fun tearDown() {
        household.disconnect()
        scope.cancel()
        fake.shutdown()
    }

    private fun showHome(onOpenQueue: (com.rahga.x2rock.viewmodel.RoomRoute) -> Unit = {}) = compose.setContent {
        X2RockTheme {
            PlayerFollowsHome(home, player)
            HomeScreen(
                onOpenQueue = onOpenQueue, onOpenFavorites = {}, onOpenSearch = {}, onOpenNowPlaying = {},
                onOpenPreferredServices = {}, onOpenAlarms = {}, onOpenAbout = {}, onOpenReport = {},
                homeViewModel = home, playerViewModel = player,
            )
        }
    }

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    /** Wait until whatever holds focus satisfies [matcher]: a room's state and focus both settle a frame or two late. */
    private fun waitForFocusOn(what: String, matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) {
            compose.onAllNodes(isFocused() and (matcher or hasAnyDescendant(matcher))).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(isFocused()).assert(matcher or hasAnyDescendant(matcher), { "focus is not on $what" })
    }

    private val playPause = hasContentDescription("Play") or hasContentDescription("Pause")

    private fun awaitRoomList() = waitForFocusOn("the first room", hasText("Bedroom"))

    @Test fun rightFromARoomLandsOnPlayPause() {
        showHome()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(playPause).fetchSemanticsNodes().isNotEmpty() }
        press(Key.DirectionRight)
        waitForFocusOn("Play/Pause", playPause)
    }

    /** Shuffle is the transport row's leftmost control here; left from it is the room list, never lost. */
    @Test fun leftFromTheLeftmostControlReturnsToTheRoomList() {
        showHome()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(playPause).fetchSemanticsNodes().isNotEmpty() }
        press(Key.DirectionRight)
        waitForFocusOn("Play/Pause", playPause)
        press(Key.DirectionLeft)   // Previous
        press(Key.DirectionLeft)   // Shuffle, the leftmost
        waitForFocusOn("Shuffle", hasContentDescription("Shuffle, off") or hasContentDescription("Shuffle, on"))
        press(Key.DirectionLeft)
        waitForFocusOn("the room list", hasText("Bedroom"))
    }

    @Test fun closingTheRoomPanelReturnsFocusToTheGroupButton() {
        showHome()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Group")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Group")).requestFocus()
        waitForFocusOn("Group", hasContentDescription("Group"))
        press(Key.DirectionCenter)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Play everywhere")).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitForFocusOn("Group", hasContentDescription("Group"))
    }

    /** Back from Queue lands on the Queue button, not on the room and not on the primary control. */
    @Test fun backFromQueueReturnsToTheQueueButton() {
        showHomeWithQueue()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Queue")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Queue")).requestFocus()
        waitForFocusOn("Queue", hasContentDescription("Queue"))
        press(Key.DirectionCenter)
        // On the queue screen once the home screen, and its Queue button, have gone. The screen's own
        // title depends on a UPnP read this fake does not answer, so it is not what is waited for.
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Queue")).fetchSemanticsNodes().isEmpty() }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitForFocusOn("Queue", hasContentDescription("Queue"))
    }

    /**
     * A queue that cannot be read — this fake answers no UPnP — shows Retry, and Retry has focus with
     * no key pressed. Nothing asked before: the first Select did nothing, and the first arrow let the
     * platform choose, which was Back (P-119).
     */
    @Test fun aQueueThatFailsToLoadOffersRetryWithFocus() {
        showHomeWithQueue()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Queue")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Queue")).requestFocus()
        waitForFocusOn("Queue", hasContentDescription("Queue"))
        press(Key.DirectionCenter)
        compose.waitUntil(20_000) { compose.onAllNodes(hasText("Retry")).fetchSemanticsNodes().isNotEmpty() }
        waitForFocusOn("Retry", hasText("Retry"))
    }

    private fun showHomeWithQueue() {
        compose.setContent {
            val nav = rememberNavController()
            X2RockTheme {
                NavHost(nav, startDestination = "home") {
                    composable("home") {
                        PlayerFollowsHome(home, player)
                        HomeScreen(
                            onOpenQueue = { room -> nav.navigate("queue/${room.groupId}") }, onOpenFavorites = {}, onOpenSearch = {},
                            onOpenNowPlaying = {}, onOpenPreferredServices = {}, onOpenAlarms = {}, onOpenAbout = {}, onOpenReport = {},
                            homeViewModel = home, playerViewModel = player,
                        )
                    }
                    composable("queue/{groupId}") { entry ->
                        val groupId = entry.arguments?.getString("groupId").orEmpty()
                        QueueScreen(
                            room = "Bedroom",
                            onBack = { nav.popBackStack() },
                            playerViewModel = player,
                            viewModel = remember(groupId) { QueueViewModel(household, SavedStateHandle(mapOf("groupId" to groupId))) },
                        )
                    }
                }
            }
        }
    }

    /**
     * Focus that reaches a room without a key does not change the selection. At launch on the
     * Shield the pane's first control left the composition (its music pane gave way to the TV
     * pane), Compose dropped focus, the platform put it on the first row, and that row selected
     * Bedroom over the stated TV room, Living Room (2026-10-11, from its logcat). Forcing focus onto
     * a row here is that same arrival with no key behind it.
     */
    @Test fun focusArrivingWithoutAKeyKeepsTheStatedTvRoom() = runBlocking<Unit> {
        val living = household.state.value.groups.first { it.name == "Living Room" }
        RoomPreferencesStore(prefs).setTvPlayer(living.coordinatorId)
        buildViewModels()
        showHome()
        compose.waitUntil(10_000) { home.selectedGroupId.value == living.id }
        waitForFocusOn("Living Room's row", hasText("Living Room"))
        compose.onNode(isFocusable() and hasText("Bedroom", substring = true)).requestFocus()
        compose.waitForIdle()
        waitForFocusOn("Living Room's row, put back", hasText("Living Room"))
        org.junit.Assert.assertEquals("the TV room must stay selected", living.id, home.selectedGroupId.value)
    }

    /** A key still moves the selection: four Downs from Bedroom's row, the first, select Living Room. */
    @Test fun aKeyStillSelectsTheRoomItReaches() {
        showHome()
        awaitRoomList()
        repeat(4) { press(Key.DirectionDown) }
        waitForFocusOn("Living Room's row", hasText("Living Room"))
        compose.waitUntil(5_000) { home.selectedGroupId.value == household.state.value.groups.first { it.name == "Living Room" }.id }
    }

    /**
     * Reset room order leaves the composition on its own press. Left to fall, focus landed on a room
     * row behind the open Settings panel, which Up and Down then selected (P-101). It goes to the row
     * above it first.
     */
    @Test fun resettingTheRoomOrderKeepsFocusInSettings() {
        val bedroom = household.state.value.groups.first { it.name == "Bedroom" }
        RoomPreferencesStore(prefs).setRoomRanks(listOf(bedroom.coordinatorId))
        buildViewModels()
        showHome()
        awaitRoomList()
        compose.onNode(isFocusable() and hasText("Settings")).requestFocus()
        press(Key.DirectionCenter)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Reset room order")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(isFocusable() and hasText("Reset room order", substring = true)).requestFocus()
        waitForFocusOn("Reset room order", hasText("Reset room order"))
        press(Key.DirectionCenter)
        waitForFocusOn("Preferred services", hasText("Preferred services"))
        org.junit.Assert.assertEquals("the room under the panel was selected", bedroom.id, home.selectedGroupId.value)
    }

    /**
     * Parked on Settings, at the foot of the list and outside it: a regroup of the selected room mints
     * it a new id, and that took focus to the room's row, so the Select meant for Settings entered the
     * pane (P-121).
     */
    @Test fun aRegroupLeavesFocusOnTheSettingsButton() {
        showHome()
        awaitRoomList()
        val bedroom = household.state.value.groups.first { it.name == "Bedroom" }
        compose.onNode(isFocusable() and hasText("Settings")).requestFocus()
        waitForFocusOn("Settings", hasText("Settings"))
        fake.pushTopology(FakePlayer.groupedTopology(coordinatorRoom = "Bedroom", memberRoom = "Kitchen"))
        compose.waitUntil(10_000) { home.selectedGroupId.value.let { it != null && it != bedroom.id } }
        compose.waitForIdle()
        Thread.sleep(500)
        compose.waitForIdle()
        waitForFocusOn("Settings, still", hasText("Settings"))
    }

    /**
     * Next leaves when the player stops offering a skip — a queue's last track — and focus on it fell
     * to the room list with no key pressed (P-102). It goes to Play/Pause.
     */
    @Test fun aControlLeavingUnderFocusHandsItToPlayPause() {
        showHome()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Next")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Next")).requestFocus()
        waitForFocusOn("Next", hasContentDescription("Next"))
        val bedroom = household.state.value.groups.first { it.name == "Bedroom" }
        fake.pushPlaybackStatus(bedroom.id, actions = mapOf("canSkip" to false))
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Next")).fetchSemanticsNodes().isEmpty() }
        waitForFocusOn("Play/Pause", playPause)
    }

    /** Bedroom's group holding [members] too, under a new id, as [FakePlayer.groupedTopology] makes one of two. */
    private fun bedroomWith(vararg members: String): JsonObject {
        val topology = FakePlayer.reachableTopology()
        val groups = topology.getAsJsonArray("groups").map { it.asJsonObject }
        val host = groups.first { it.get("name").asString == "Bedroom" }
        members.forEach { name ->
            groups.first { it.get("name").asString == name }.getAsJsonArray("playerIds").forEach { host.getAsJsonArray("playerIds").add(it) }
        }
        host.addProperty("id", host.get("id").asString.substringBeforeLast(":") + ":" + (System.nanoTime() % 1_000_000_000))
        topology.add("groups", JsonArray().apply { groups.filter { it.get("name").asString !in members }.forEach { add(it) } })
        return topology
    }

    /**
     * In the room panel, with a room above the focused one leaving the group: focus stays on its room.
     * It stayed on the place in the list, which the next room had moved up into, and Select took that
     * one out instead.
     */
    @Test fun aRoomLeavingTheGroupAboveKeepsFocusOnItsRoom() {
        showHome()
        awaitRoomList()
        fake.pushTopology(bedroomWith("Dining Room", "Kitchen", "Living Room"))
        compose.waitUntil(10_000) { household.state.value.groups.any { it.playerIds.size == 4 } }
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Group")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Group")).requestFocus()
        press(Key.DirectionCenter)
        val leave = hasContentDescription("Leave")
        compose.waitUntil(10_000) { compose.onAllNodes(leave, useUnmergedTree = true).fetchSemanticsNodes().size == 3 }
        val kitchen = isFocusable() and hasText("Kitchen") and leave
        compose.onNode(kitchen).requestFocus()
        waitForFocusOn("Kitchen's row", hasText("Kitchen"))

        fake.pushTopology(bedroomWith("Kitchen", "Living Room"))
        compose.waitUntil(10_000) { compose.onAllNodes(leave, useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
        compose.waitForIdle()
        waitForFocusOn("Kitchen's row, still", hasText("Kitchen"))
    }

    /** Take out the last room in the group's list: its row leaves under focus, which goes to one beside it. */
    @Test fun aRoomTakenOutHandsFocusToTheRowBesideIt() {
        showHome()
        awaitRoomList()
        fake.pushTopology(bedroomWith("Dining Room", "Kitchen"))
        compose.waitUntil(10_000) { household.state.value.groups.any { it.playerIds.size == 3 } }
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Group")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Group")).requestFocus()
        press(Key.DirectionCenter)
        val leave = hasContentDescription("Leave")
        compose.waitUntil(10_000) { compose.onAllNodes(leave, useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
        compose.onNode(isFocusable() and hasText("Dining Room") and leave).requestFocus()
        press(Key.DirectionCenter)
        fake.pushTopology(bedroomWith("Kitchen"))
        compose.waitUntil(10_000) { compose.onAllNodes(leave, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        waitForFocusOn("Kitchen's row", hasText("Kitchen"))
    }

    private fun hold(key: Key) {
        compose.onRoot().performKeyInput { keyDown(key) }
        compose.waitForIdle()
        compose.onRoot().performKeyInput { advanceEventTime(900); keyUp(key) }
        compose.waitForIdle()
    }

    private val moving = hasText("Moving", substring = true)

    @Test fun aHeldLeftOnARoomPicksItUp() {
        showHome()
        awaitRoomList()
        hold(Key.DirectionLeft)
        compose.waitUntil(5_000) { compose.onAllNodes(moving, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The same hold begun in the pane only leaves it: it went on to pick up the room it landed on. */
    @Test fun aLeftHeldOutOfThePaneDoesNotPickUpTheRoom() {
        showHome()
        awaitRoomList()
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Shuffle, off") or hasContentDescription("Shuffle, on")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Shuffle, off") or hasContentDescription("Shuffle, on")).requestFocus()
        hold(Key.DirectionLeft)
        waitForFocusOn("the room list", hasText("Bedroom"))
        org.junit.Assert.assertTrue("picked the room up", compose.onAllNodes(moving, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
}
