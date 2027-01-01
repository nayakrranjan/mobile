package st.monochrome.app.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews

/**
 * Application-scoped coordinator between [WidgetPlaybackObserver] and Android's [AppWidgetManager]
 * across both 4x2 (wide) and 2x2 (compact) Now Playing widget providers.
 *
 * Independent of MainActivity and MainViewModel.
 */
class WidgetHost internal constructor(
    private val context: Context,
    private val observer: WidgetPlaybackObserver,
    private val wideComponent: ComponentName = ComponentName(context, NowPlayingWideWidgetProvider::class.java),
    private val compactComponent: ComponentName = ComponentName(context, NowPlayingCompactWidgetProvider::class.java),
    private val widgetIdsLookup: (ComponentName) -> IntArray = { component ->
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(component) ?: IntArray(0)
    },
    private val widgetUpdater: (Int, RemoteViews) -> Unit = { widgetId, views ->
        AppWidgetManager.getInstance(context)?.updateAppWidget(widgetId, views)
    },
    private val remoteViewsRenderer: ((WidgetSize, WidgetDisplayState, WidgetArtworkResult) -> RemoteViews)? = null,
    private val widgetOptionsLookup: (Int) -> Bundle? = { widgetId ->
        AppWidgetManager.getInstance(context)?.getAppWidgetOptions(widgetId)
    },
    private val actionIntentsFactory: ((WidgetSize, WidgetDisplayState) -> WidgetActionPendingIntents?)? = null,
) {
    constructor(context: Context, observer: WidgetPlaybackObserver) : this(
        context = context.applicationContext,
        observer = observer,
        wideComponent = ComponentName(context.applicationContext, NowPlayingWideWidgetProvider::class.java),
        compactComponent = ComponentName(context.applicationContext, NowPlayingCompactWidgetProvider::class.java),
        actionIntentsFactory = { size, state ->
            WidgetActionIntents.forState(context.applicationContext, size, state)
        },
    )

    private val stateLock = Any()
    private val deliveryLock = Any()
    private var sinkRegistered = false
    private var latestAuthoritativeSeq = 0L
    private var latestAuthoritativeRender: WidgetRenderedState? = null
    private var latestDeliveredSeq = -1L
    private val latestDeliveredIds = HashSet<Int>()

    fun hasInstalledWidgets(): Boolean =
        installedIds(wideComponent, emptySet(), null).isNotEmpty() ||
            installedIds(compactComponent, emptySet(), null).isNotEmpty()

    /**
     * Reconciles widget presence across both provider components and toggles [WidgetPlaybackObserver]
     * activation accordingly. Safe to call repeatedly during startup and provider callbacks.
     */
    fun reconcilePresence(
        excludedIds: Set<Int> = emptySet(),
        disabledComponent: ComponentName? = null,
    ): Boolean {
        ensureRenderSink()
        val wideIds = installedIds(wideComponent, excludedIds, disabledComponent)
        val compactIds = installedIds(compactComponent, excludedIds, disabledComponent)
        val anyPresent = wideIds.isNotEmpty() || compactIds.isNotEmpty()

        observer.setWidgetsPresent(anyPresent)
        if (!anyPresent) {
            synchronized(stateLock) {
                ++latestAuthoritativeSeq
                latestAuthoritativeRender = null
                latestDeliveredSeq = -1L
                latestDeliveredIds.clear()
            }
        }
        return anyPresent
    }

    fun onEnabled() {
        reconcilePresence()
    }

    fun onDeleted(deletedWidgetIds: IntArray) {
        reconcilePresence(excludedIds = deletedWidgetIds.toSet())
    }

    fun onDisabled(component: ComponentName) {
        reconcilePresence(disabledComponent = component)
    }

    fun onUpdate(size: WidgetSize, appWidgetIds: IntArray) {
        onUpdateInternal(size, appWidgetIds, explicitOptions = null)
    }

    fun onOptionsChanged(size: WidgetSize, appWidgetId: Int, newOptions: Bundle? = null) {
        onUpdateInternal(size, intArrayOf(appWidgetId), explicitOptions = newOptions)
    }

    private fun onUpdateInternal(size: WidgetSize, appWidgetIds: IntArray, explicitOptions: Bundle?) {
        if (appWidgetIds.isEmpty()) {
            reconcilePresence()
            return
        }
        val seqBefore = synchronized(stateLock) { latestAuthoritativeSeq }
        reconcilePresence()
        val (seq, authoritative, alreadyDelivered) = synchronized(stateLock) {
            val current = observer.renderedState.value ?: latestAuthoritativeRender
            val seqNow = latestAuthoritativeSeq
            val sameBatch = seqNow > seqBefore && latestDeliveredSeq == seqNow && appWidgetIds.all { it in latestDeliveredIds }
            Triple(seqNow, current, sameBatch)
        }
        if (alreadyDelivered) return
        val toRender = authoritative ?: PLACEHOLDER_RENDER
        pushUpdatesForSize(
            size = size,
            appWidgetIds = appWidgetIds,
            rendered = toRender,
            expectedSeq = seq,
            isPlaceholder = authoritative == null,
            explicitOptions = explicitOptions,
        )
    }

    fun onRestored(size: WidgetSize, newWidgetIds: IntArray) {
        onUpdate(size, newWidgetIds)
    }

    internal fun onRenderedState(rendered: WidgetRenderedState) {
        val seq = synchronized(stateLock) {
            latestAuthoritativeRender = rendered
            ++latestAuthoritativeSeq
        }
        val wideIds = installedIds(wideComponent, emptySet(), null)
        val compactIds = installedIds(compactComponent, emptySet(), null)
        if (wideIds.isNotEmpty()) {
            pushUpdatesForSize(WidgetSize.SIZE_4X2, wideIds, rendered, seq, isPlaceholder = false)
        }
        if (compactIds.isNotEmpty()) {
            pushUpdatesForSize(WidgetSize.SIZE_2X2, compactIds, rendered, seq, isPlaceholder = false)
        }
    }

    private fun ensureRenderSink() {
        val shouldRegister = synchronized(stateLock) {
            if (sinkRegistered) {
                false
            } else {
                sinkRegistered = true
                true
            }
        }
        if (shouldRegister) {
            observer.setRenderSink(::onRenderedState)
        }
    }

    private fun installedIds(
        component: ComponentName,
        excludedIds: Set<Int>,
        disabledComponent: ComponentName?,
    ): IntArray {
        if (disabledComponent != null && disabledComponent == component) return IntArray(0)
        val raw = runCatching { widgetIdsLookup(component) }.getOrDefault(IntArray(0))
        if (excludedIds.isEmpty() || raw.isEmpty()) return raw
        return raw.filterNot { it in excludedIds }.toIntArray()
    }

    private fun pushUpdatesForSize(
        size: WidgetSize,
        appWidgetIds: IntArray,
        rendered: WidgetRenderedState,
        expectedSeq: Long,
        isPlaceholder: Boolean,
        explicitOptions: Bundle? = null,
    ) {
        if (appWidgetIds.isEmpty()) return
        val shouldSkip = synchronized(stateLock) {
            if (isPlaceholder) {
                latestAuthoritativeSeq != expectedSeq || latestAuthoritativeRender != null || observer.renderedState.value != null
            } else {
                latestAuthoritativeSeq > expectedSeq
            }
        }
        if (shouldSkip) return

        val renderer = remoteViewsRenderer
        val actions = if (renderer == null) {
            actionIntentsFactory?.invoke(size, rendered.displayState)
        } else {
            null
        }
        val sharedViews: RemoteViews? = when {
            renderer != null -> runCatching {
                renderer(size, rendered.displayState, rendered.artwork)
            }.getOrNull() ?: return
            size == WidgetSize.SIZE_2X2 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> runCatching {
                WidgetRenderer.renderResponsive(
                    size = size,
                    context = context,
                    state = rendered.displayState,
                    artwork = rendered.artwork,
                    actions = actions,
                )
            }.getOrNull() ?: return
            else -> null
        }
        val preApi31WideByLayout = if (sharedViews == null) HashMap<Int, RemoteViews>(2) else null

        synchronized(deliveryLock) {
            for (widgetId in appWidgetIds) {
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) continue
                val superseded = synchronized(stateLock) {
                    if (isPlaceholder) {
                        latestAuthoritativeSeq != expectedSeq || latestAuthoritativeRender != null || observer.renderedState.value != null
                    } else {
                        latestAuthoritativeSeq > expectedSeq
                    }
                }
                if (superseded) return
                val views = if (sharedViews != null) {
                    sharedViews
                } else {
                    val isLandscape = context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    val options = explicitOptions ?: runCatching { widgetOptionsLookup(widgetId) }.getOrNull()
                    val layoutId = WidgetRenderer.selectWideLayout(options, isLandscape)
                    val cache = preApi31WideByLayout ?: continue
                    cache[layoutId] ?: runCatching {
                        WidgetRenderer.renderResponsive(
                            context = context,
                            size = size,
                            state = rendered.displayState,
                            artwork = rendered.artwork,
                            actions = actions,
                            options = options,
                        )
                    }.getOrNull()?.also { cache[layoutId] = it } ?: continue
                }
                // Isolate launcher/Binder failures per widget instance so remaining widgets still update.
                val updated = runCatching { widgetUpdater(widgetId, views) }.isSuccess
                if (updated && !isPlaceholder) {
                    Log.i(
                        TAG,
                        "updated size=$size widgetId=$widgetId active=${rendered.displayState.isActive} " +
                            "playing=${rendered.displayState.isPlaying}",
                    )
                    synchronized(stateLock) {
                        if (latestAuthoritativeSeq == expectedSeq) {
                            if (latestDeliveredSeq != expectedSeq) {
                                latestDeliveredIds.clear()
                                latestDeliveredSeq = expectedSeq
                            }
                            latestDeliveredIds.add(widgetId)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "WidgetHost"
        val PLACEHOLDER_RENDER = WidgetRenderedState(
            displayState = WidgetDisplayState.EMPTY,
            artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
        )
    }
}
