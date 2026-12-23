package com.xiaojin.fallguard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FallDetectorTest {

    private class Sim(detector: FallDetector) {
        val detector = detector
        var time = 0L
        var detected = false

        fun feed(magnitude: Float) {
            if (detector.feed(time, magnitude)) detected = true
            time += 20
        }

        fun feedFor(durationMs: Long, magnitude: (Int) -> Float) {
            var i = 0
            val end = time + durationMs
            while (time < end) {
                feed(magnitude(i))
                i++
            }
        }

        /** 走一段完整流程：静止 → 失重 → 撞击 → 撞击后静止。 */
        fun simulateFall(
            freeFallMs: Long,
            freeFallMag: Float,
            impactMag: Float,
            postImpactMs: Long = 2400,
            stillnessMag: (Int) -> Float = { i -> if (i % 2 == 0) 9.9f else 9.7f }
        ) {
            feedFor(1000) { 9.8f }
            feedFor(freeFallMs) { freeFallMag }
            feed(impactMag)
            feedFor(postImpactMs, stillnessMag)
        }
    }

    private fun medium() = FallDetector(FallDetector.Config.forSensitivity(Sensitivity.MEDIUM))

    @Test
    fun typicalFallIsDetected() {
        val sim = Sim(medium())
        sim.simulateFall(freeFallMs = 300, freeFallMag = 1.2f, impactMag = 35f)
        assertTrue("失重+撞击+静止 应该触发跌倒", sim.detected)
    }

    @Test
    fun normalWalkingDoesNotTrigger() {
        val sim = Sim(medium())
        sim.feedFor(10_000) { i -> if (i % 2 == 0) 7f else 13f }
        assertFalse("正常走路不应触发", sim.detected)
    }

    @Test
    fun hardSitDownDoesNotTrigger() {
        val sim = Sim(medium())
        // 坐下时的冲击：没有失重，峰值也不到强撞击阈值
        sim.feedFor(1000) { 9.8f }
        sim.feed(20f)
        sim.feedFor(2500) { 9.8f }
        assertFalse("用力坐下不应触发", sim.detected)
    }

    @Test
    fun freeFallWithoutImpactDoesNotTrigger() {
        val sim = Sim(medium())
        sim.feedFor(1000) { 9.8f }
        sim.feedFor(300) { 1.0f }
        sim.feedFor(4000) { 9.8f }
        assertFalse("只有失重没有撞击不应触发", sim.detected)
    }

    @Test
    fun impactButStillMovingDoesNotTrigger() {
        val sim = Sim(medium())
        sim.simulateFall(
            freeFallMs = 300,
            freeFallMag = 1.2f,
            impactMag = 35f,
            stillnessMag = { i -> if (i % 2 == 0) 5f else 15f }
        )
        assertFalse("撞击后还在剧烈活动，不应触发", sim.detected)
    }

    @Test
    fun cooldownPreventsRepeatTrigger() {
        val sim = Sim(medium())
        sim.simulateFall(freeFallMs = 300, freeFallMag = 1.2f, impactMag = 35f)
        assertTrue(sim.detected)

        // 冷却期内再来一次，不应再次触发
        sim.detected = false
        sim.feedFor(1000) { 9.8f }
        sim.simulateFall(freeFallMs = 300, freeFallMag = 1.2f, impactMag = 35f)
        assertFalse("冷却期内不应重复触发", sim.detected)

        // 等冷却时间过去后再跌倒，应能再次触发
        sim.feedFor(11_000) { 9.8f }
        sim.detected = false
        sim.simulateFall(freeFallMs = 300, freeFallMag = 1.2f, impactMag = 35f)
        assertTrue("冷却结束后应能再次触发", sim.detected)
    }

    @Test
    fun sensitivityLevelsDiffer() {
        val configs = Sensitivity.entries.associateWith { FallDetector.Config.forSensitivity(it) }

        // 一次比较“轻”的跌倒：较短的失重 + 较低的撞击
        val high = Sim(FallDetector(configs[Sensitivity.HIGH]!!))
        high.simulateFall(freeFallMs = 160, freeFallMag = 2.0f, impactMag = 21f)
        assertTrue("高灵敏度应能检测到", high.detected)

        val low = Sim(FallDetector(configs[Sensitivity.LOW]!!))
        low.simulateFall(freeFallMs = 160, freeFallMag = 2.0f, impactMag = 21f)
        assertFalse("低灵敏度不应检测到这次较轻的跌倒", low.detected)
    }

    @Test
    fun directStrongImpactWithStillnessIsDetected() {
        val sim = Sim(medium())
        sim.feedFor(1000) { 9.8f }
        sim.feed(45f)                       // 没有明显失重，但出现 4.5g 强撞击
        sim.feedFor(2500) { 9.8f }          // 之后保持静止
        assertTrue("强撞击后保持静止应触发", sim.detected)
    }
}
