package st.monochrome.app.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import st.monochrome.app.MainActivity

enum class WidgetAction(val intentAction: String) {
    TOGGLE_PLAY_PAUSE(WidgetActionIntents.ACTION_TOGGLE_PLAY_PAUSE),
    PREVIOUS(WidgetActionIntents.ACTION_PREVIOUS),
    NEXT(WidgetActionIntents.ACTION_NEXT),
    TOGGLE_LIKE(WidgetActionIntents.ACTION_TOGGLE_LIKE),
    ;

    companion object {
        fun fromIntentAction(action: String?): WidgetAction? =
            entries.firstOrNull { it.intentAction == action }
    }
}

data class ParsedWidgetAction(
    val action: WidgetAction,
    val expectedTrackId: String,
    val widgetSize: WidgetSize?,
)

/**
 * Builds explicit, immutable [PendingIntent]s with collision-safe request codes for all interactive
 * widget actions and validates incoming [WidgetActionReceiver] broadcasts.
 */
object WidgetActionIntents {
    const val ACTION_TOGGLE_PLAY_PAUSE = "st.monochrome.app.widget.action.TOGGLE_PLAY_PAUSE"
    const val ACTION_PREVIOUS = "st.monochrome.app.widget.action.PREVIOUS"
    const val ACTION_NEXT = "st.monochrome.app.widget.action.NEXT"
    const val ACTION_TOGGLE_LIKE = "st.monochrome.app.widget.action.TOGGLE_LIKE"
    const val ACTION_OPEN_PLAYER = "st.monochrome.app.widget.action.OPEN_PLAYER"
    const val ACTION_OPEN_APP = "st.monochrome.app.widget.action.OPEN_APP"

    const val EXTRA_EXPECTED_TRACK_ID = "st.monochrome.app.widget.extra.EXPECTED_TRACK_ID"
    const val EXTRA_WIDGET_SIZE = "st.monochrome.app.widget.extra.WIDGET_SIZE"

    private const val BROADCAST_URI_SCHEME = "monochrome-widget"
    private const val BROADCAST_URI_AUTHORITY = "action"
    private const val QUERY_TRACK = "track"
    private const val BROADCAST_REQUEST_CODE_BASE = 40_000
    private const val ACTIVITY_REQUEST_CODE_BASE = 41_000
    private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    fun forState(
        context: Context,
        size: WidgetSize,
        state: WidgetDisplayState,
    ): WidgetActionPendingIntents {
        val openIntent = createOpenPendingIntent(
            context = context,
            size = size,
            openPlayer = state.isActive,
        )
        if (size == WidgetSize.SIZE_2X2) {
            return WidgetActionPendingIntents(openPlayer = openIntent)
        }
        val expectedTrackId = state.trackId?.takeIf { it.isNotBlank() }
        if (!state.isActive || expectedTrackId == null) {
            return WidgetActionPendingIntents(openPlayer = openIntent)
        }
        return WidgetActionPendingIntents(
            openPlayer = openIntent,
            togglePlayPause = createBroadcastPendingIntent(
                context = context,
                action = WidgetAction.TOGGLE_PLAY_PAUSE,
                expectedTrackId = expectedTrackId,
                size = size,
            ),
            previous = if (state.hasPrevious) {
                createBroadcastPendingIntent(
                    context = context,
                    action = WidgetAction.PREVIOUS,
                    expectedTrackId = expectedTrackId,
                    size = size,
                )
            } else {
                null
            },
            next = if (state.hasNext) {
                createBroadcastPendingIntent(
                    context = context,
                    action = WidgetAction.NEXT,
                    expectedTrackId = expectedTrackId,
                    size = size,
                )
            } else {
                null
            },
            toggleLike = if (state.isLikeKnown) {
                createBroadcastPendingIntent(
                    context = context,
                    action = WidgetAction.TOGGLE_LIKE,
                    expectedTrackId = expectedTrackId,
                    size = size,
                )
            } else {
                null
            },
        )
    }

    fun createOpenIntent(
        context: Context,
        openPlayer: Boolean,
    ): Intent = Intent(context.applicationContext, MainActivity::class.java).apply {
        setPackage(context.applicationContext.packageName)
        action = if (openPlayer) ACTION_OPEN_PLAYER else ACTION_OPEN_APP
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        putExtra(MainActivity.EXTRA_OPEN_PLAYER, openPlayer)
    }

    fun createBroadcastIntent(
        context: Context,
        action: WidgetAction,
        expectedTrackId: String,
        size: WidgetSize,
    ): Intent = Intent(context.applicationContext, WidgetActionReceiver::class.java).apply {
        setPackage(context.applicationContext.packageName)
        this.action = action.intentAction
        // Distinct data URI per (size, action, expectedTrackId) prevents FLAG_UPDATE_CURRENT from
        // mutating extras on older PendingIntents retained by stale launcher RemoteViews.
        data = Uri.Builder()
            .scheme(BROADCAST_URI_SCHEME)
            .authority(BROADCAST_URI_AUTHORITY)
            .appendPath(size.name.lowercase())
            .appendPath(action.name.lowercase())
            .appendQueryParameter(QUERY_TRACK, expectedTrackId)
            .build()
        putExtra(EXTRA_EXPECTED_TRACK_ID, expectedTrackId)
        putExtra(EXTRA_WIDGET_SIZE, size.name)
    }

    fun parse(intent: Intent?): ParsedWidgetAction? {
        if (intent == null) return null
        val action = WidgetAction.fromIntentAction(intent.action) ?: return null
        val expectedTrackId = intent.getStringExtra(EXTRA_EXPECTED_TRACK_ID)?.takeIf { it.isNotBlank() } ?: return null
        val uri = intent.data
        if (uri != null) {
            if (uri.scheme != BROADCAST_URI_SCHEME || uri.authority != BROADCAST_URI_AUTHORITY) return null
            if (uri.getQueryParameter(QUERY_TRACK) != expectedTrackId) return null
        }
        val size = intent.getStringExtra(EXTRA_WIDGET_SIZE)?.let { raw ->
            runCatching { WidgetSize.valueOf(raw) }.getOrNull()
        }
        return ParsedWidgetAction(
            action = action,
            expectedTrackId = expectedTrackId,
            widgetSize = size,
        )
    }

    internal fun broadcastRequestCode(size: WidgetSize, action: WidgetAction, expectedTrackId: String): Int =
        31 * (BROADCAST_REQUEST_CODE_BASE + size.ordinal * WidgetAction.entries.size + action.ordinal) +
            expectedTrackId.hashCode()

    internal fun openRequestCode(size: WidgetSize, openPlayer: Boolean): Int =
        ACTIVITY_REQUEST_CODE_BASE + size.ordinal * 2 + if (openPlayer) 1 else 0

    private fun createOpenPendingIntent(
        context: Context,
        size: WidgetSize,
        openPlayer: Boolean,
    ): PendingIntent = PendingIntent.getActivity(
        context.applicationContext,
        openRequestCode(size, openPlayer),
        createOpenIntent(context, openPlayer),
        PENDING_INTENT_FLAGS,
    )

    private fun createBroadcastPendingIntent(
        context: Context,
        action: WidgetAction,
        expectedTrackId: String,
        size: WidgetSize,
    ): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        broadcastRequestCode(size, action, expectedTrackId),
        createBroadcastIntent(context, action, expectedTrackId, size),
        PENDING_INTENT_FLAGS,
    )
}
