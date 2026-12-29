package st.monochrome.app.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import st.monochrome.app.MonoApp

/**
 * Non-exported receiver for explicit Now Playing widget playback and favourite actions.
 */
class WidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val parsed = WidgetActionIntents.parse(intent) ?: return
        val dispatcher = dispatcherOverride?.invoke(context)
            ?: (context.applicationContext as? MonoApp)?.containerOrNull?.widgetActionDispatcher
            ?: return
        val pendingResult = goAsync()
        dispatcher.dispatch(parsed) {
            pendingResult?.finish()
        }
    }

    internal companion object {
        @Volatile
        internal var dispatcherOverride: ((Context) -> WidgetActionDispatcher?)? = null
    }
}
