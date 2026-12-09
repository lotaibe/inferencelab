package lab.inference.gateway.application

import lab.inference.gateway.application.service.CapacityTuner
import lab.inference.gateway.domain.EngineSignals
import lab.inference.gateway.domain.capacity.AdaptiveBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapacityTunerTest {
    private fun signals(blocks: Long? = 696, blockSize: Long? = 64) =
        EngineSignals(0, 0.5, 4.0, 0.0, 0.0, blocks, blockSize)

    @Test fun `follows the engine's KV size when told to`() {
        val tuner = CapacityTuner(10_000, 16, engineFraction = 0.95, adaptive = null)
        assertTrue(tuner.apply(signals(), stale = false, utilisation = 0.0, now = 0))
        assertEquals(42_316, tuner.engineBudget())
        assertEquals(64, tuner.blockSize())
    }

    @Test fun `reports no change when the engine repeats itself`() {
        val tuner = CapacityTuner(10_000, 16, engineFraction = 0.95, adaptive = null)
        tuner.apply(signals(), stale = false, utilisation = 0.0, now = 0)
        assertFalse(tuner.apply(signals(), stale = false, utilisation = 0.0, now = 1))
    }

    @Test fun `keeps the configured budget when not following the engine`() {
        val tuner = CapacityTuner(10_000, 16, engineFraction = null, adaptive = null)
        assertFalse(tuner.apply(signals(), stale = false, utilisation = 0.0, now = 0))
        assertEquals(10_000, tuner.engineBudget())
        assertEquals(64, tuner.blockSize())
    }

    @Test fun `ignores signals without a KV size`() {
        val tuner = CapacityTuner(10_000, 16, engineFraction = 0.95, adaptive = null)
        assertFalse(tuner.apply(signals(blocks = null), stale = false, utilisation = 0.0, now = 0))
        assertFalse(tuner.apply(null, stale = true, utilisation = 0.0, now = 0))
        assertEquals(10_000, tuner.engineBudget())
    }

    @Test fun `reports a change when the adaptive budget moves`() {
        val adaptive = AdaptiveBudget(
            AdaptiveBudget.Settings(
                minBudget = 4_096, maxBudget = 60_000, initialBudget = 40_000, kvHigh = 0.9, kvLow = 0.6,
                preemptionsPerSecHigh = 1.0, waitingHigh = 4.0, decreaseFactor = 0.8, increaseStep = 1_024,
                ewmaAlpha = 0.3, decreaseCooldownMs = 0, safeModeBudget = 8_000,
            ),
        )
        val tuner = CapacityTuner(10_000, 16, engineFraction = null, adaptive = adaptive)
        assertTrue(tuner.apply(null, stale = true, utilisation = 0.0, now = 0))
        assertEquals(8_000, adaptive.budget)
    }
}
