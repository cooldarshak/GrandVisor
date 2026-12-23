package app.grandvisor

import android.content.pm.PackageManager
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a remote's arrows reach on a page laid out the way home is. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land-television", sdk = [34])
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
class RemoteFocusTest {
    @get:Rule val rule = createComposeRule()

    @Test fun televisionTransportTakesOneDownToFeedsAndLeftBackToPlay() {
        val play=FocusRequester()
        val feeds=FocusRequester()
        rule.setContent {
            val input=LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            Row(Modifier.fillMaxSize(),verticalAlignment=Alignment.Bottom) {
                Row(Modifier.remoteTransport(feeds)) {
                    SecondaryButton("Play",Modifier.testTag("play").focusRequester(play)) {}
                    SecondaryButton("Speed",Modifier.testTag("speed")) {}
                }
                Column(Modifier.remoteTools(play)) {
                    SecondaryButton("Feeds",Modifier.testTag("feeds").focusRequester(feeds)) {}
                    SecondaryButton("Layout",Modifier.testTag("layout")) {}
                    SecondaryButton("Data",Modifier.testTag("data")) {}
                }
            }
        }
        rule.runOnIdle { play.requestFocus() }
        press(Key.DirectionDown)
        assertFocus("feeds")
        press(Key.DirectionDown)
        assertFocus("layout")
        press(Key.DirectionDown)
        assertFocus("data")
        press(Key.DirectionLeft)
        assertFocus("play")
        press(Key.DirectionRight)
        assertFocus("speed")
        press(Key.DirectionDown)
        assertFocus("feeds")
    }

    @Test fun televisionLeftEdgeReturnsToSelectedTabWithoutInterceptingHorizontalCards() {
        val tab=FocusRequester()
        val content=FocusRequester()
        val second=FocusRequester()
        rule.setContent {
            val input=LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.tvNavigationFocus(content){}) {
                    SecondaryButton("Home",Modifier.testTag("home")) {}
                    SecondaryButton("Calendar",Modifier.testTag("calendar").focusRequester(tab)) {}
                }
                Row(Modifier.browseContentFocus(content,tab,true)) {
                    SecondaryButton("First",Modifier.testTag("first")) {}
                    SecondaryButton("Second",Modifier.testTag("second").focusRequester(second)) {}
                }
            }
        }
        rule.runOnIdle { second.requestFocus() }
        press(Key.DirectionLeft)
        assertFocus("first")
        press(Key.DirectionLeft)
        assertFocus("calendar")
        press(Key.DirectionUp)
        assertFocus("home")
        press(Key.DirectionRight)
        assertFocus("first")
    }

    private fun press(key: Key) {
        rule.onRoot().performKeyInput { pressKey(key) }
        rule.waitForIdle()
    }

    private fun assertFocus(tag: String) = rule.onNodeWithTag(tag).assertIsFocused()

    /**
     * Home's carousel with the remote on a slide's button, on a device that says it's a TV. With
     * Compose's own TV scrolling (no [PhoneScrolling]) this never settles: the test times out.
     */    @Test
    fun theCarouselStaysPutUnderTheRemote() {
        shadowOf(RuntimeEnvironment.getApplication().packageManager)
            .setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        lateinit var pager: PagerState
        val play = FocusRequester()
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(LocalBringIntoViewSpec provides PhoneScrolling) {
                pager = rememberPagerState(initialPage = 1500) { 3000 }
                ArtPage(
                    image = null,
                    artKey = null,
                    title = "GrandVisor",
                    listState = rememberLazyListState(),
                    heroBox = {
                        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { index ->
                            Box(Modifier.fillMaxSize()) {
                                Column(Modifier.align(Alignment.BottomStart).padding(20.dp)) {
                                    PrimaryButton("Play", modifier = if (index == 1500) Modifier.focusRequester(play) else Modifier) {}
                                }
                            }
                        }
                    },
                ) {
                    item { Box(Modifier.fillMaxWidth().height(400.dp)) }
                }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { play.requestFocus() }
        rule.mainClock.advanceTimeBy(3_000)
        rule.waitForIdle()

        assertEquals(1500, pager.currentPage)
        assertEquals(0f, pager.currentPageOffsetFraction)
    }

    @Test
    fun theSeekBarMovesOnArrowsAndSeeksOnSelect() {
        val moves = mutableListOf<Long>()
        var done = 0
        val bar = FocusRequester()
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .testTag("bar")
                        .focusRequester(bar)
                        .remoteScrub(remember { MutableInteractionSource() }, { moves += it }, { done++ })
                        .fillMaxWidth()
                        .height(40.dp)
                )
                SecondaryButton("Play", Modifier.testTag("play")) {}
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { bar.requestFocus() }
        rule.waitForIdle()
        assertFocus("bar")

        press(Key.DirectionRight)
        press(Key.DirectionLeft)
        assertFocus("bar")
        assertEquals(listOf(30_000L, -30_000L), moves)
        val before = done
        press(Key.DirectionCenter)
        assertEquals(before + 1, done)

        press(Key.DirectionDown)
        assertFocus("play")
        // Moving away seeks too, in case the presses hadn't settled yet.
        assertEquals(before + 2, done)
        press(Key.DirectionUp)
        assertFocus("bar")
    }

    @Test
    fun holdingAnArrowSpeedsTheSeekBarUp() {
        assertEquals(30_000L, remoteScrubStepMs(0))
        assertEquals(10_000L, remoteScrubStepMs(1))
        assertEquals(30_000L, remoteScrubStepMs(20))
        assertEquals(60_000L, remoteScrubStepMs(60))
    }

    @Test
    fun theArrowsLeaveTheTopBarAndComeBack() {
        val first = FocusRequester()
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            val pager = rememberPagerState(initialPage = 1500) { 3000 }
            ArtPage(
                image = null,
                artKey = null,
                title = "GrandVisor",
                listState = rememberLazyListState(),
                trailing = { backdrop ->
                    Row {
                        GlyphButton(Icons.Rounded.Settings, "Calendar", Modifier.testTag("calendar").focusRequester(first), backdrop) {}
                        GlyphButton(Icons.Rounded.Settings, "Settings", Modifier.testTag("settings"), backdrop) {}
                    }
                },
                heroBox = {
                    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) {
                            Column(Modifier.align(Alignment.BottomStart).padding(20.dp)) {
                                PrimaryButton("Play", modifier = Modifier.testTag("play")) {}
                            }
                        }
                    }
                },
            ) {
                item {
                    Box(Modifier.fillMaxWidth().padding(20.dp)) {
                        SecondaryButton("Row", Modifier.testTag("row")) {}
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { first.requestFocus() }
        rule.waitForIdle()

        assertFocus("calendar")
        press(Key.DirectionRight)
        assertFocus("settings")
        press(Key.DirectionDown)
        assertFocus("play")
        press(Key.DirectionDown)
        assertFocus("row")
        press(Key.DirectionUp)
        assertFocus("play")
        press(Key.DirectionUp)
        assertFocus("calendar")
    } 
    @Test
    fun theTvHeaderRemainsReachableAfterScrollingTheHeroAway() {
        val calendar = FocusRequester()
        val row = FocusRequester()
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            ArtPage(
                image = null,
                artKey = null,
                title = "GrandVisor",
                listState = rememberLazyListState(initialFirstVisibleItemIndex = 1),
                backdrop = {},
                tvHeaderFocus = calendar,
                trailing = { backdrop ->
                    Row {
                        GlyphButton(Icons.Rounded.Settings, "Calendar", Modifier.testTag("calendar").focusRequester(calendar), backdrop) {}
                        GlyphButton(Icons.Rounded.Settings, "Settings", Modifier.testTag("settings"), backdrop) {}
                    }
                },
            ) {
                item {
                    SecondaryButton("Row", Modifier.testTag("row").focusRequester(row).padding(20.dp)) {}
                }
                item { Box(Modifier.fillMaxWidth().height(600.dp)) }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { row.requestFocus() }
        assertFocus("row")
        press(Key.DirectionUp)
        assertFocus("calendar")
        press(Key.DirectionRight)
        assertFocus("settings")
    }

    @Test
    fun appleSliderCanBeAdjustedAndCommittedWithTheRemote() {
        val focus = FocusRequester()
        var value by mutableFloatStateOf(0.5f)
        var finished = 0
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            Box(Modifier.fillMaxSize()) {
                AppleSlider(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.testTag("apple-slider").focusRequester(focus),
                    valueRange = 0f..1f,
                    onValueChangeFinished = { finished++ },
                )
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { focus.requestFocus() }
        rule.waitForIdle()
        assertFocus("apple-slider")

        press(Key.DirectionRight)
        rule.runOnIdle { assertEquals(0.51f, value, 0.001f) }
        press(Key.DirectionLeft)
        rule.runOnIdle { assertEquals(0.5f, value, 0.001f) }
        repeat(4) { press(Key.DirectionRight) }
        rule.runOnIdle { assertEquals(0.54f, value, 0.001f) }
        assertFocus("apple-slider")
        repeat(4) { press(Key.DirectionLeft) }
        rule.runOnIdle { assertEquals(0.5f, value, 0.001f) }
        rule.runOnIdle { assertTrue(finished >= 10) }
    }

    @Test
    fun sliderDpadAccelerationUsesComposeKeyRepeatsNotNativeEvents() {
        assertEquals(0.51f, sliderDpadValue(0.5f, 0f, 1f, 1, 1), 0.0001f)
        assertEquals(0.55f, sliderDpadValue(0.5f, 0f, 1f, 1, 8), 0.0001f)
        assertEquals(0.45f, sliderDpadValue(0.5f, 0f, 1f, -1, 8), 0.0001f)
        assertEquals(0f, sliderDpadValue(0.01f, 0f, 1f, -1, 8), 0.0001f)
    }

    @Test
    fun tvCanReachMapMoveAndResizeControlsWithoutTouchArrangementMode() {
        assertTrue(shouldShowMapControls(isTv = true, arranging = false, floating = false, docked = false))
        assertTrue(shouldShowMapControls(isTv = false, arranging = true, floating = false, docked = false))
        assertTrue(shouldShowMapControls(isTv = false, arranging = false, floating = true, docked = false))
        assertTrue(shouldShowMapControls(isTv = true, arranging = false, floating = true, docked = true))
        assertFalse(shouldShowMapControls(isTv = false, arranging = false, floating = false, docked = false))
    }


    @Test
    fun towerViewportStaysAtFirstClassificationSlotWhenLeaderChanges(){
        val drivers=(listOf("81" to "PIA","1" to "VER","6" to "HAD")+
            (7..23).map{it.toString() to "D$it"}).toMap()
        val timing=SessionTiming("Qualifying",drivers.mapValues{(n,name)->DriverInfo(n,name,0xff4477aa.toInt())},
            emptyMap(),emptyMap(),floatArrayOf(),false,emptyList(),1000L)
        fun order(first:List<String>):List<Pair<String,CardState>> =
            (first+drivers.keys.filter{it !in first}).mapIndexed{i,n->
                n to CardState(i+1,emptyList(),emptyList(),null,null,null,false)
            }
        var rows by mutableStateOf(order(listOf("81","1","6")))
        val selected=mutableListOf<String>()
        val header=TowerSessionHeaderData("QUALIFYING","TRACK CLEAR",androidx.compose.ui.graphics.Color.Green,"Q1",emptyList())
        rule.setContent{
            AppTheme{
                Box(Modifier.width(379.dp).height(180.dp)){
                    TimingTowerContents(timing.drivers,timing.isRace,rows,header,emptyMap(),emptyMap(),null,Settings.KMH,true,
                        onDriver={selected.add(it)})
                }
            }
        }
        fun first(name:String)=rule.onNodeWithContentDescription("Position 1, $name.",substring=true)
        first("PIA").assertIsDisplayed()
        rule.runOnIdle{rows=order(listOf("1","81","6"))}
        first("VER").assertIsDisplayed()
        rule.runOnIdle{rows=order(listOf("6","1","81"))}
        first("HAD").assertIsDisplayed().performClick()
        rule.runOnIdle{assertEquals(listOf("6"),selected)}
    }
}
