package st.monochrome.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import st.monochrome.app.MonoApp

/**
 * Shared [AppWidgetProvider] base that delegates all lifecycle callbacks to [WidgetHost]
 * without starting PlaybackService or depending on Activity/ViewModel components.
 */
abstract class BaseNowPlayingWidgetProvider(
    private val size: WidgetSize,
) : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        resolveHost(context)?.onEnabled()
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        resolveHost(context)?.onUpdate(size, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        resolveHost(context)?.onOptionsChanged(size, appWidgetId, newOptions)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        resolveHost(context)?.onDeleted(appWidgetIds)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        resolveHost(context)?.onDisabled(ComponentName(context.applicationContext, javaClass))
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray?, newWidgetIds: IntArray?) {
        super.onRestored(context, oldWidgetIds, newWidgetIds)
        if (newWidgetIds != null && newWidgetIds.isNotEmpty()) {
            resolveHost(context)?.onRestored(size, newWidgetIds)
        } else {
            resolveHost(context)?.reconcilePresence()
        }
    }

    internal companion object {
        @Volatile
        internal var testHostOverride: ((Context) -> WidgetHost?)? = null

        private fun resolveHost(context: Context): WidgetHost? =
            testHostOverride?.invoke(context)
                ?: (context.applicationContext as? MonoApp)?.containerOrNull?.widgetHost
    }
}

class NowPlayingWideWidgetProvider : BaseNowPlayingWidgetProvider(WidgetSize.SIZE_4X2)

class NowPlayingCompactWidgetProvider : BaseNowPlayingWidgetProvider(WidgetSize.SIZE_2X2)
