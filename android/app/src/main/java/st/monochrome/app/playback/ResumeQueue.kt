package st.monochrome.app.playback

import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import androidx.media3.common.Player
import androidx.media3.session.MediaButtonReceiver
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import st.monochrome.app.data.Track
import st.monochrome.app.widget.WidgetPlaybackObserver
import st.monochrome.core.decodeTrack

data class SavedItem(val track: Track, val source: QueueSource, val from: String?)

data class SavedQueue(val items: List<SavedItem>, val index: Int, val positionMs: Long, val shuffle: Boolean, val repeat: Int)

sealed interface ResumeLoadOutcome {
    data class Loaded(val queue: SavedQueue) : ResumeLoadOutcome
    data object Absent : ResumeLoadOutcome
    data object Failed : ResumeLoadOutcome
}

/**
 * Coordinates one-shot initial queue restoration while guarding [player] against queue selection
 * and clearing events that occur while disk I/O is in flight.
 */
internal suspend fun restoreInitialQueueIfUnmodified(
    player: Player,
    loadOutcome: suspend () -> ResumeLoadOutcome,
    applySavedQueue: (SavedQueue) -> Unit,
    onCompleted: (WidgetPlaybackObserver.InitialRestoreOutcome) -> Unit,
    isDestroyed: () -> Boolean = { false },
) {
    if (isDestroyed()) return
    if (player.mediaItemCount > 0) {
        onCompleted(WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
        return
    }
    val queueModifiedDuringLoad = AtomicBoolean(false)
    val guardListener = object : Player.Listener {
        override fun onEvents(p: Player, events: Player.Events) {
            if (p.mediaItemCount > 0 ||
                events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                ) ||
                (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && p.playWhenReady)
            ) {
                queueModifiedDuringLoad.set(true)
            }
        }
    }
    player.addListener(guardListener)
    try {
        val outcome = loadOutcome()
        if (isDestroyed()) return
        if (queueModifiedDuringLoad.get() || player.mediaItemCount > 0) {
            onCompleted(WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
            return
        }
        when (outcome) {
            is ResumeLoadOutcome.Loaded -> {
                player.removeListener(guardListener)
                applySavedQueue(outcome.queue)
                onCompleted(WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
            }
            ResumeLoadOutcome.Absent -> {
                onCompleted(WidgetPlaybackObserver.InitialRestoreOutcome.ABSENT)
            }
            ResumeLoadOutcome.Failed -> {
                onCompleted(WidgetPlaybackObserver.InitialRestoreOutcome.FAILED)
            }
        }
    } finally {
        player.removeListener(guardListener)
    }
}

object ResumeQueue {
    private const val BEFORE = 50
    private const val AFTER = 150

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "resume.json"))

    fun loadOutcome(context: Context): ResumeLoadOutcome = try {
        val rawBytes = synchronized(this) {
            val baseFile = File(context.filesDir, "resume.json")
            val backupFile = File(context.filesDir, "resume.json.bak")
            if (!baseFile.exists() && !backupFile.exists()) {
                return ResumeLoadOutcome.Absent
            }
            file(context).readFully()
        }
        val json = JSONObject(rawBytes.decodeToString())
        val list = json.getJSONArray("tracks")
        val index = json.getInt("index")
        val sources = json.optJSONArray("sources")
        val from = json.optJSONArray("from")
        val items = (0 until list.length()).map { i ->
            decodeTrack(list.getString(i))?.let { track ->
                val source = QueueSource.entries.firstOrNull { it.name == sources?.optString(i) } ?: QueueSource.Context
                SavedItem(track, source, from?.optString(i)?.ifEmpty { null })
            }
        }
        val current = items.getOrNull(index) ?: return ResumeLoadOutcome.Absent
        val kept = items.filterNotNull()
        ResumeLoadOutcome.Loaded(
            SavedQueue(kept, kept.indexOfFirst { it === current }, json.getLong("position"), json.getBoolean("shuffle"), json.getInt("repeat")),
        )
    } catch (_: java.io.FileNotFoundException) {
        ResumeLoadOutcome.Absent
    } catch (_: Exception) {
        ResumeLoadOutcome.Failed
    }

    fun load(context: Context): SavedQueue? = (loadOutcome(context) as? ResumeLoadOutcome.Loaded)?.queue

    fun save(context: Context, json: String) = runCatching {
        synchronized(this) {
            val f = file(context)
            val out = f.startWrite()
            try {
                out.write(json.encodeToByteArray())
                f.finishWrite(out)
            } catch (e: Exception) {
                f.failWrite(out)
                throw e
            }
        }
    }

    fun snapshot(player: Player): String? {
        if (player.mediaItemCount == 0) return null
        val at = player.currentMediaItemIndex
        val from = (at - BEFORE).coerceAtLeast(0)
        val to = (at + AFTER).coerceAtMost(player.mediaItemCount)
        val tracks = JSONArray()
        val sources = JSONArray()
        val origins = JSONArray()
        var index = 0
        for (i in from until to) {
            val item = player.getMediaItemAt(i)
            val encoded = item.encodedTrack ?: continue
            if (i == at) index = tracks.length()
            tracks.put(encoded)
            sources.put(item.source.name)
            origins.put(item.from.orEmpty())
        }
        if (tracks.length() == 0) return null
        return JSONObject()
            .put("tracks", tracks)
            .put("sources", sources)
            .put("from", origins)
            .put("index", index)
            .put("position", if (player.playbackState == Player.STATE_ENDED) 0 else player.currentPosition.coerceAtLeast(0))
            .put("shuffle", player.shuffleModeEnabled)
            .put("repeat", player.repeatMode)
            .toString()
    }
}

class ResumeListener(private val context: Context, private val scope: CoroutineScope) : Player.Listener {
    private var job: Job? = null
    private var ticker: Job? = null

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
            ticker?.cancel()
            ticker = if (!player.isPlaying) null else scope.launch {
                while (true) {
                    delay(10_000)
                    save(player)
                }
            }
        }
        if (!events.containsAny(
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED,
            )
        ) return
        save(player)
    }

    private fun save(player: Player) {
        val json = ResumeQueue.snapshot(player) ?: return
        val previous = job
        job = scope.launch(Dispatchers.IO) {
            previous?.join()
            ResumeQueue.save(context, json)
        }
    }
}

class ResumeReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean = ResumeQueue.load(context) != null
}
