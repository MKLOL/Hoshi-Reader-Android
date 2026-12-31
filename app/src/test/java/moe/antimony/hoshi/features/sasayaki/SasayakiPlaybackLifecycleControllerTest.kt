package moe.antimony.hoshi.features.sasayaki

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SasayakiPlaybackLifecycleControllerTest {
    @Test
    fun headphoneDisconnectAndFocusLossStopTheTickerAndAllowOneTapResume() {
        for (reason in listOf(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)) {
            val harness = lifecycleHarness()
            harness.controller.attachEngine(harness.engine)
            val commands = SasayakiPlaybackCommandCoordinator(
                harness.playbackState, harness.controller, SasayakiCueNavigationController(null),
            )
            val start = { commands.start(1f, {}, {}) }
            val pause = { commands.pause(true, {}, {}) }
            start()
            harness.events.clear()
            val listener = SasayakiExternalPauseListener(pause)
            listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            assertTrue(harness.playbackState.isPlaying)
            assertTrue(harness.events.isEmpty())

            listener.onPlayWhenReadyChanged(false, reason)
            assertFalse(harness.playbackState.isPlaying)
            assertEquals(listOf("engine-pause", "scheduler-stop"), harness.events)
            commands.toggle(harness.playbackState.isPlaying, start, pause)
            assertTrue(harness.playbackState.isPlaying)
            assertEquals("scheduler-post", harness.events.last())
        }
    }

    @Test
    fun startAttachesEngineMarksPlaybackAndStartsTickingInOrder() {
        val harness = lifecycleHarness()

        assertFalse(
            harness.controller.start(
                rate = 1.25f,
                markPlayedOnce = { harness.events += "mark-played" },
                afterMarkedPlaying = { harness.events += "after-playing:${harness.playbackState.isPlaying}" },
            ),
        )

        harness.controller.attachEngine(harness.engine)

        assertTrue(
            harness.controller.start(
                rate = 1.25f,
                markPlayedOnce = { harness.events += "mark-played" },
                afterMarkedPlaying = { harness.events += "after-playing:${harness.playbackState.isPlaying}" },
            ),
        )

        assertTrue(harness.playbackState.isPlaying)
        assertEquals(
            listOf("engine-start:1.25", "mark-played", "after-playing:true", "scheduler-post"),
            harness.events,
        )
    }

    @Test
    fun pauseStopsTickingUpdatesMediaSessionAndRestoresTemporaryPositionWhenRequested() {
        val harness = lifecycleHarness()
        harness.controller.attachEngine(harness.engine)
        harness.controller.start(rate = 1f, markPlayedOnce = {}, afterMarkedPlaying = {})
        harness.events.clear()

        harness.controller.pause(
            restoreTemporaryPosition = true,
            updateMediaSession = { harness.events += "update-session:${harness.playbackState.isPlaying}" },
            restoreTemporaryPositionIfNeeded = { harness.events += "restore-temporary" },
        )

        assertFalse(harness.playbackState.isPlaying)
        assertEquals(
            listOf("engine-pause", "scheduler-stop", "update-session:false", "restore-temporary"),
            harness.events,
        )
    }

    @Test
    fun firstPlayRestartsARoundedEndButKeepsDeliberateSeeks() {
        for (position in listOf(0, 55_000, 59_000, 59_700, 60_000)) {
            val h = lifecycleHarness()
            h.engine.durationMs = 60_000
            h.engine.currentPositionMs = position
            h.controller.attachEngine(h.engine)
            assertTrue(h.controller.start(1f, {}, {}))
            assertEquals(position >= 59_000, "engine-seek:0" in h.events)
        }
        val h = lifecycleHarness()
        h.engine.durationMs = 60_000
        h.engine.currentPositionMs = 59_700
        h.controller.attachEngine(h.engine)
        h.controller.seekTo(59_700)
        h.controller.start(1f, {}, {})
        assertFalse("engine-seek:0" in h.events)
        assertTrue(h.playbackState.isPlaying)
    }

    @Test
    fun aFinishedAudiobookIsReallyPausedAndPlaysAgainFromTheStart() {
        val harness = lifecycleHarness()
        harness.controller.attachEngine(harness.engine)
        harness.controller.start(rate = 1f, markPlayedOnce = {}, afterMarkedPlaying = {})
        harness.events.clear()

        harness.controller.markCompleted(updateMediaSession = {})

        // Otherwise the player goes on by itself after the next seek, with the button showing Play.
        assertEquals(listOf("engine-pause", "scheduler-stop"), harness.events)
        assertFalse(harness.playbackState.isPlaying)
        harness.events.clear()

        assertTrue(harness.controller.start(rate = 1f, markPlayedOnce = {}, afterMarkedPlaying = {}))
        assertEquals(listOf("scheduler-stop", "engine-seek:0"), harness.events)
        assertTrue(harness.playbackState.completeSeek()?.startPlayback == true)
        harness.controller.start(rate = 1f, markPlayedOnce = {}, afterMarkedPlaying = {})
        assertTrue(harness.playbackState.isPlaying)
        assertEquals("scheduler-post", harness.events.last())

        // A seek back from the end plays on from there, not from the start.
        harness.controller.markCompleted(updateMediaSession = {})
        harness.controller.seekTo(5_000)
        harness.events.clear()
        harness.controller.start(rate = 1f, markPlayedOnce = {}, afterMarkedPlaying = {})
        assertEquals(listOf("engine-start:1.0", "scheduler-post"), harness.events)
    }

    @Test
    fun seekDefersTickUntilEngineReportsCompletion() {
        val harness = lifecycleHarness()
        harness.controller.attachEngine(harness.engine)
        harness.controller.start(rate = 1f, markPlayedOnce = {}, afterMarkedPlaying = {})
        harness.events.clear()

        assertTrue(
            harness.controller.beginSeek(
                seconds = 12.5,
                startPlayback = true,
                updateCue = true,
                savePosition = true,
                displayCue = null,
            ),
        )

        assertFalse(harness.playbackState.isPlaying)
        assertTrue(harness.playbackState.hasPendingSeek)
        assertNull(harness.controller.updateTick())
        assertEquals(listOf("scheduler-stop", "engine-pause", "engine-seek:12500"), harness.events)

        val completed = harness.playbackState.completeSeek()
        assertEquals(12.5, completed?.seconds ?: -1.0, 0.0)
    }

    @Test
    fun tickReadsEngineTimeOnlyWhenEngineIsAvailableAndNoSeekIsPending() {
        val harness = lifecycleHarness()

        assertNull(harness.controller.updateTick())

        harness.engine.currentPositionMs = 2_500
        harness.engine.durationMs = 10_000
        harness.controller.attachEngine(harness.engine)
        val tick = harness.controller.updateTick()

        assertEquals(2.5, harness.playbackState.currentTime, 0.0)
        assertEquals(10.0, harness.playbackState.duration, 0.0)
        assertTrue(tick?.shouldSavePosition == true)
    }

    @Test
    fun previewEndingInsideATickNeverRearmsThePausedTimer() {
        val harness = lifecycleHarness()
        val controller = harness.controller
        controller.attachEngine(harness.engine)
        controller.start(1f, {}, {})
        harness.playbackState.setStopPlaybackTime(2.0)
        var scheduled = 0
        fun tick() = controller.runScheduledTick({
            if (controller.updateTick()?.shouldStopPlayback == true) controller.pause(true, {}, {})
        }, { scheduled++ })
        harness.engine.durationMs = 10_000
        harness.engine.currentPositionMs = 1_500
        tick()
        assertEquals(1, scheduled)
        harness.engine.currentPositionMs = 2_500
        tick()
        assertFalse(harness.playbackState.isPlaying)
        tick() // Even a stale queued callback must not restart the loop.
        assertEquals(1, scheduled)
        assertEquals("scheduler-stop", harness.events.last())
    }

    @Test
    fun releaseStopsTickingReleasesEngineAndDetachesIt() {
        val harness = lifecycleHarness()
        harness.controller.attachEngine(harness.engine)

        harness.controller.releaseEngine()

        assertEquals(listOf("scheduler-stop", "engine-release"), harness.events)
        assertNull(harness.controller.updateTick())
    }

    private fun lifecycleHarness(): LifecycleHarness {
        val events = mutableListOf<String>()
        val playbackState = SasayakiPlaybackStateCoordinator(initialPosition = 0.0)
        val engine = FakePlaybackEngine(events)
        val scheduler = FakeTickScheduler(events)
        val controller = SasayakiPlaybackLifecycleController(
            playbackState = playbackState,
            tickScheduler = scheduler,
        )
        return LifecycleHarness(
            playbackState = playbackState,
            engine = engine,
            controller = controller,
            events = events,
        )
    }

    private data class LifecycleHarness(
        val playbackState: SasayakiPlaybackStateCoordinator,
        val engine: FakePlaybackEngine,
        val controller: SasayakiPlaybackLifecycleController,
        val events: MutableList<String>,
    )

    private class FakeTickScheduler(
        private val events: MutableList<String>,
    ) : SasayakiTickScheduler {
        override fun postTick() {
            events += "scheduler-post"
        }

        override fun stopTicking() {
            events += "scheduler-stop"
        }
    }

    private class FakePlaybackEngine(
        private val events: MutableList<String>,
    ) : SasayakiPlaybackEngine {
        override var durationMs: Int = 0
        override var currentPositionMs: Int = 0

        override fun start(rate: Float) {
            events += "engine-start:$rate"
        }

        override fun pause() {
            events += "engine-pause"
        }

        override fun setRate(rate: Float) {
            events += "engine-rate:$rate"
        }

        override fun seekTo(positionMs: Int) {
            events += "engine-seek:$positionMs"
        }

        override fun release() {
            events += "engine-release"
        }
    }
}
