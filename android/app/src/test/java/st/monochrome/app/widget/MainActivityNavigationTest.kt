package st.monochrome.app.widget

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import st.monochrome.app.MainActivity
import st.monochrome.app.ui.OpenPlayerAction
import st.monochrome.app.ui.resolveOpenPlayerAction

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34], application = Application::class)
class MainActivityNavigationTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun openIntentConsumesExtraOneShotForActiveWarmAndEmptyStarts() {
        val openPlayer = MutableStateFlow(false)

        // Active widget launch intent sets openPlayer and strips one-shot extra.
        val activeIntent = WidgetActionIntents.createOpenIntent(context, openPlayer = true)
        assertTrue(MainActivity.applyOpenPlayerExtra(activeIntent, openPlayer))
        assertTrue(openPlayer.value)
        assertFalse(activeIntent.hasExtra(MainActivity.EXTRA_OPEN_PLAYER))

        // Re-running handle on the same consumed intent (e.g. recreation) does not re-trigger.
        openPlayer.value = false
        assertFalse(MainActivity.applyOpenPlayerExtra(activeIntent, openPlayer))
        assertFalse(openPlayer.value)

        // Empty widget onNewIntent cancels an unconsumed pending request cleanly.
        openPlayer.value = true
        val emptyIntent = WidgetActionIntents.createOpenIntent(context, openPlayer = false)
        assertTrue(MainActivity.applyOpenPlayerExtra(emptyIntent, openPlayer))
        assertFalse(openPlayer.value)

        // Unrelated launcher intent leaves openPlayer state untouched.
        openPlayer.value = true
        val plainIntent = Intent(Intent.ACTION_MAIN)
        assertFalse(MainActivity.applyOpenPlayerExtra(plainIntent, openPlayer))
        assertTrue(openPlayer.value)
    }

    @Test
    fun resolveOpenPlayerActionWaitsForColdStartRestoreAndExpandsWhenActive() {
        // Nothing requested.
        assertEquals(
            OpenPlayerAction.WAIT,
            resolveOpenPlayerAction(requestedOpen = false, playerActive = true, playerConnected = true, restoreSettled = true),
        )

        // Warm start or active remote state expands immediately and consumes request.
        assertEquals(
            OpenPlayerAction.EXPAND_AND_CONSUME,
            resolveOpenPlayerAction(requestedOpen = true, playerActive = true, playerConnected = false, restoreSettled = false),
        )

        // Cold start while MediaController is connecting must WAIT rather than dropping request.
        assertEquals(
            OpenPlayerAction.WAIT,
            resolveOpenPlayerAction(requestedOpen = true, playerActive = false, playerConnected = false, restoreSettled = false),
        )

        // Connected but PlaybackService still restoring initial queue must continue waiting.
        assertEquals(
            OpenPlayerAction.WAIT,
            resolveOpenPlayerAction(requestedOpen = true, playerActive = false, playerConnected = true, restoreSettled = false),
        )

        // Slow restoration past any arbitrary delay window still stays WAIT while restoreSettled=false,
        // then expands cleanly once active queue finishes restoring.
        assertEquals(
            OpenPlayerAction.WAIT,
            resolveOpenPlayerAction(requestedOpen = true, playerActive = false, playerConnected = true, restoreSettled = false),
        )
        assertEquals(
            OpenPlayerAction.EXPAND_AND_CONSUME,
            resolveOpenPlayerAction(requestedOpen = true, playerActive = true, playerConnected = true, restoreSettled = true),
        )

        // Restored/active playback inside PlaybackService while MediaController IPC has not yet delivered
        // playerActive=true must continue waiting rather than dropping the open-player request.
        assertEquals(
            OpenPlayerAction.WAIT,
            resolveOpenPlayerAction(
                requestedOpen = true,
                playerActive = false,
                playerConnected = true,
                restoreSettled = true,
                hasLocalPlayback = true,
            ),
        )

        // Definitive empty queue, restore failure, and connection failure all settle restoreSettled=true
        // with playerActive=false and hasLocalPlayback=false, consuming without expanding.
        assertEquals(
            OpenPlayerAction.CONSUME_WITHOUT_EXPAND,
            resolveOpenPlayerAction(
                requestedOpen = true,
                playerActive = false,
                playerConnected = true,
                restoreSettled = true,
                hasLocalPlayback = false,
            ),
        )
    }
}
