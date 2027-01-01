package st.monochrome.app.playback

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResumeListenerTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val executor = Executors.newSingleThreadExecutor()
    private val ioDispatcher = executor.asCoroutineDispatcher()

    @After
    fun tearDown() {
        executor.shutdownNow()
        ResumeQueue.clear(context)
    }

    @Test
    fun rapidTracksAndSeeksCoalesceToLatestAndFlushOnServiceDestroy() {
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val firstWriteStarted = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val writes = mutableListOf<String>()
        val clears = AtomicInteger(0)

        val listener = ResumeListener(
            scope = serviceScope,
            writeSnapshot = { json, _ ->
                if (writes.isEmpty()) {
                    firstWriteStarted.countDown()
                    releaseFirstWrite.await(3, TimeUnit.SECONDS)
                }
                synchronized(writes) { writes.add(json) }
            },
            clearSnapshot = { _ -> clears.incrementAndGet() },
            ioDispatcher = ioDispatcher,
        )

        val player = ListenerPlayer()
        player.addListener(listener)

        // Track 1 starts first write (blocked on IO).
        player.setItems(listOf(fakeItem("t1"), fakeItem("t2")), index = 0, positionMs = 1_000L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(firstWriteStarted.await(2, TimeUnit.SECONDS))

        // Rapid track switch + consecutive seek before first IO finishes -> must coalesce to t2@9500ms.
        player.setItems(listOf(fakeItem("t1"), fakeItem("t2")), index = 1, positionMs = 4_000L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        player.setItems(listOf(fakeItem("t1"), fakeItem("t2")), index = 1, positionMs = 9_500L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Cancel service scope (simulating PlaybackService.onDestroy) while write burst is pending.
        serviceScope.cancel()
        releaseFirstWrite.countDown()
        executor.shutdown()
        assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS))

        assertEquals(0, clears.get())
        assertTrue("Latest snapshot t2@9500 must be persisted despite service destroy", writes.last().contains("\"index\":1"))
        assertTrue(writes.last().contains("\"position\":9500"))
    }

    @Test
    fun queueClearDuringInFlightWriteClearsInsteadOfResurrectingAndFailedRestorePreservesDisk() {
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val firstWriteStarted = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val ops = mutableListOf<String>()

        val listener = ResumeListener(
            scope = serviceScope,
            writeSnapshot = { json, _ ->
                if (ops.isEmpty()) {
                    firstWriteStarted.countDown()
                    releaseFirstWrite.await(3, TimeUnit.SECONDS)
                }
                synchronized(ops) { ops.add("WRITE:$json") }
            },
            clearSnapshot = { _ ->
                synchronized(ops) { ops.add("CLEAR") }
            },
            ioDispatcher = ioDispatcher,
        )

        val player = ListenerPlayer()
        player.addListener(listener)

        // Failed restoration / initial empty state before any queue appeared must NEVER clear disk.
        player.setItems(emptyList(), index = 0, positionMs = 0L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ops.isEmpty())

        // Play Track A, then clear queue while Track A's write is in flight.
        player.setItems(listOf(fakeItem("tA")), index = 0, positionMs = 500L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(firstWriteStarted.await(2, TimeUnit.SECONDS))

        player.setItems(emptyList(), index = 0, positionMs = 0L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        releaseFirstWrite.countDown()

        executor.shutdown()
        assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS))

        assertEquals("Final operation after queue clear must be CLEAR", "CLEAR", ops.last())
        serviceScope.cancel()
    }

    @Test
    fun destroyedServiceWorkerCannotOverwriteNewerServiceInstanceSnapshot() {
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val exec1 = Executors.newSingleThreadExecutor()
        val exec2 = Executors.newSingleThreadExecutor()
        val worker1Ready = CountDownLatch(1)
        val releaseWorker1 = CountDownLatch(1)

        try {
            val listener1 = ResumeListener(
                scope = scope1,
                writeSnapshot = { json, seq ->
                    worker1Ready.countDown()
                    releaseWorker1.await(3, TimeUnit.SECONDS)
                    ResumeQueue.saveIfLatest(context, json, seq)
                },
                clearSnapshot = { seq -> ResumeQueue.clearIfLatest(context, seq) },
                ioDispatcher = exec1.asCoroutineDispatcher(),
            )
            val listener2 = ResumeListener(
                scope = scope2,
                writeSnapshot = { json, seq -> ResumeQueue.saveIfLatest(context, json, seq) },
                clearSnapshot = { seq -> ResumeQueue.clearIfLatest(context, seq) },
                ioDispatcher = exec2.asCoroutineDispatcher(),
            )

            val player1 = ListenerPlayer()
            player1.addListener(listener1)
            player1.setItems(listOf(fakeItem("old-1")), index = 0, positionMs = 1_111L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(worker1Ready.await(2, TimeUnit.SECONDS))

            // Service 1 destroyed; Service 2 recreated and writes newer snapshot before Worker 1 resumes.
            scope1.cancel()
            val player2 = ListenerPlayer()
            player2.addListener(listener2)
            player2.setItems(listOf(fakeItem("new-2")), index = 0, positionMs = 2_222L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            exec2.shutdown()
            assertTrue(exec2.awaitTermination(3, TimeUnit.SECONDS))

            // Unblock stale Worker 1 from destroyed Service 1: must NOT overwrite Service 2's file.
            releaseWorker1.countDown()
            exec1.shutdown()
            assertTrue(exec1.awaitTermination(3, TimeUnit.SECONDS))

            val stored = File(context.filesDir, "resume.json").readText()
            assertTrue("Newer service snapshot must survive stale worker from destroyed service", stored.contains("new-2"))
            assertTrue(stored.contains("\"position\":2222"))
            assertFalse("Stale worker must not overwrite newer snapshot", stored.contains("old-1"))
        } finally {
            scope1.cancel()
            scope2.cancel()
            exec1.shutdownNow()
            exec2.shutdownNow()
        }
    }

    private fun fakeItem(id: String): MediaItem {
        val extras = Bundle().apply {
            putString("mono.track", "{\"id\":\"$id\"}")
            putString("mono.source", QueueSource.Context.name)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Title $id").setExtras(extras).build())
            .build()
    }

    private class ListenerPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        private var items: List<MediaItem> = emptyList()
        private var index = 0
        private var posMs = 0L

        init {
            // Initialize SimpleBasePlayer's lazy baseline state as empty so the first setItems
            // call emits a genuine timeline transition to attached listeners.
            playbackState
        }

        fun setItems(nextItems: List<MediaItem>, index: Int, positionMs: Long) {
            items = nextItems
            this.index = if (nextItems.isEmpty()) 0 else index.coerceIn(0, nextItems.lastIndex)
            posMs = positionMs
            invalidateState()
        }

        override fun getState(): State {
            val base = State.Builder().setAvailableCommands(
                Player.Commands.Builder().addAll(
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                    Player.COMMAND_GET_METADATA,
                ).build(),
            )
            if (items.isEmpty()) {
                return base.setPlaylist(emptyList()).setPlaybackState(Player.STATE_IDLE).build()
            }
            val data = items.map { MediaItemData.Builder(it.mediaId).setMediaItem(it).build() }
            return base
                .setPlaylist(data)
                .setCurrentMediaItemIndex(index)
                .setContentPositionMs(posMs)
                .setPlaybackState(Player.STATE_READY)
                .build()
        }

        override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()
    }
}
