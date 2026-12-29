package moe.antimony.hoshi.features.sasayaki

import org.junit.Assert.assertEquals
import org.junit.Test

class SasayakiPlaybackCommandCoordinatorTest {
    @Test
    fun skipForwardSeeksByConfiguredSecondsAndClampsToDuration() {
        val harness = commandHarness()

        harness.commands.skipForward(
            currentTime = 28.0,
            duration = 30.0,
            seconds = 10,
            isPlaying = false,
        )

        assertEquals(30.0, harness.state.completeSeek()?.seconds ?: -1.0, 0.0)
    }

    @Test
    fun skipBackwardSeeksByConfiguredSecondsAndClampsToZero() {
        val harness = commandHarness()

        harness.commands.skipBackward(
            currentTime = 3.0,
            seconds = 5,
            isPlaying = false,
        )

        assertEquals(0.0, harness.state.completeSeek()?.seconds ?: -1.0, 0.0)
    }

    @Test
    fun movingOnFromAReplayedCueSavesThePlaceAgain() {
        for (move in listOf<SasayakiPlaybackCommandCoordinator.() -> Unit>(
            { previousCue(currentTime = 8.0, delay = 0.0, isPlaying = true) },
            { skipForward(currentTime = 8.0, duration = 100.0, seconds = 10, isPlaying = true) },
            { skipBackward(currentTime = 8.0, seconds = 5, isPlaying = true) },
            { mediaSessionSeek(positionMs = 9_000, isPlaying = true) },
        )) {
            val harness = commandHarness()
            harness.state.setTemporaryPlaybackReturnPosition(40.0)
            harness.state.setStopPlaybackTime(9.0)

            harness.commands.move()

            harness.state.completeSeek()
            harness.state.markPlaying()
            val tick = harness.state.updateTick(currentPositionMs = 20_000, durationMs = 100_000)
            assertEquals(true, tick.shouldSavePosition)
            assertEquals(false, tick.shouldStopPlayback)
            assertEquals(null, harness.state.restoreTemporaryPlaybackPositionIfNeeded())
        }
    }

    @Test
    fun pausingAReplayedCueForgetsWhereItWouldHaveStopped() {
        val state = commandHarness().state
        state.setTemporaryPlaybackReturnPosition(40.0)
        state.setStopPlaybackTime(9.0)

        assertEquals(40.0, state.restoreTemporaryPlaybackPositionIfNeeded())

        state.markPlaying()
        assertEquals(false, state.updateTick(currentPositionMs = 41_000, durationMs = 100_000).shouldStopPlayback)
    }

    private fun commandHarness(): CommandHarness {
        val state = SasayakiPlaybackStateCoordinator(initialPosition = 0.0)
        val lifecycle = SasayakiPlaybackLifecycleController(
            playbackState = state,
            tickScheduler = NoOpTickScheduler,
        )
        lifecycle.attachEngine(NoOpPlaybackEngine)
        return CommandHarness(
            state = state,
            commands = SasayakiPlaybackCommandCoordinator(
                playbackState = state,
                playbackLifecycle = lifecycle,
                cueNavigation = SasayakiCueNavigationController(matchData = null),
            ),
        )
    }

    private data class CommandHarness(
        val state: SasayakiPlaybackStateCoordinator,
        val commands: SasayakiPlaybackCommandCoordinator,
    )

    private object NoOpTickScheduler : SasayakiTickScheduler {
        override fun postTick() = Unit
        override fun stopTicking() = Unit
    }

    private object NoOpPlaybackEngine : SasayakiPlaybackEngine {
        override val durationMs: Int = 0
        override val currentPositionMs: Int = 0

        override fun start(rate: Float) = Unit
        override fun pause() = Unit
        override fun setRate(rate: Float) = Unit
        override fun seekTo(positionMs: Int) = Unit
        override fun release() = Unit
    }
}
