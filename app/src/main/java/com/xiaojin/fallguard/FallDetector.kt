package com.xiaojin.fallguard

import kotlin.math.sqrt

/**
 * 三阶段跌倒检测：失重（自由落体）→ 撞击 → 撞击后保持静止。
 *
 * 纯 Kotlin 实现，不依赖 Android SDK，方便单元测试。
 * 输入是加速度传感器（含重力）的合加速度大小，单位 m/s²；静止时约等于 9.8。
 */
class FallDetector(private val config: Config) {

    data class Config(
        /** 低于该值视为失重，m/s² */
        val freeFallThreshold: Float,
        /** 失重至少持续多久才算一次自由落体，毫秒 */
        val freeFallMinMs: Long,
        /** 高于该值视为撞击，m/s² */
        val impactThreshold: Float,
        /** 自由落体结束后多久内出现撞击才有效，毫秒 */
        val impactMaxWaitMs: Long,
        /** 没检测到自由落体时，直接判定为撞击的更高阈值，m/s² */
        val directImpactThreshold: Float,
        /** 撞击后先等待一段时间再判断是否静止，毫秒 */
        val quietDelayMs: Long,
        /** 静止判断窗口长度，毫秒 */
        val stillnessWindowMs: Long,
        /** 窗口内加速度标准差不超过该值视为静止，m/s² */
        val stillnessStdMax: Float,
        /** 触发一次后的冷却时间，避免重复报警，毫秒 */
        val cooldownMs: Long
    ) {
        companion object {
            fun forSensitivity(level: Sensitivity): Config = when (level) {
                Sensitivity.LOW -> Config(
                    freeFallThreshold = 3.0f,
                    freeFallMinMs = 220,
                    impactThreshold = 28.0f,
                    impactMaxWaitMs = 1200,
                    directImpactThreshold = 42.0f,
                    quietDelayMs = 900,
                    stillnessWindowMs = 1800,
                    stillnessStdMax = 1.2f,
                    cooldownMs = 12000
                )
                Sensitivity.MEDIUM -> Config(
                    freeFallThreshold = 4.0f,
                    freeFallMinMs = 180,
                    impactThreshold = 24.0f,
                    impactMaxWaitMs = 1200,
                    directImpactThreshold = 38.0f,
                    quietDelayMs = 800,
                    stillnessWindowMs = 1500,
                    stillnessStdMax = 1.8f,
                    cooldownMs = 10000
                )
                Sensitivity.HIGH -> Config(
                    freeFallThreshold = 5.0f,
                    freeFallMinMs = 120,
                    impactThreshold = 20.0f,
                    impactMaxWaitMs = 1500,
                    directImpactThreshold = 34.0f,
                    quietDelayMs = 600,
                    stillnessWindowMs = 1200,
                    stillnessStdMax = 2.5f,
                    cooldownMs = 8000
                )
            }
        }
    }

    private enum class State { MONITORING, FREE_FALL, POST_IMPACT, COOLDOWN }

    private var state = State.MONITORING
    private var freeFallStart = -1L
    private var freeFallEnd = -1L
    private var impactTime = 0L
    private var cooldownUntil = 0L
    private val window = ArrayList<Float>()

    /**
     * 喂入一次加速度数据。
     * @param timestampMs 事件时间（毫秒，单调递增即可）
     * @param magnitude 含重力的合加速度大小（m/s²）
     * @return true 表示确认发生跌倒，应立刻触发报警
     */
    fun feed(timestampMs: Long, magnitude: Float): Boolean {
        if (state == State.COOLDOWN) {
            if (timestampMs < cooldownUntil) return false
            state = State.MONITORING
        }

        when (state) {
            State.MONITORING -> {
                if (magnitude < config.freeFallThreshold) {
                    if (freeFallStart < 0) freeFallStart = timestampMs
                    if (timestampMs - freeFallStart >= config.freeFallMinMs) {
                        state = State.FREE_FALL
                        freeFallEnd = timestampMs
                    }
                } else {
                    freeFallStart = -1L
                    if (magnitude >= config.directImpactThreshold) {
                        state = State.POST_IMPACT
                        impactTime = timestampMs
                        window.clear()
                    }
                }
            }

            State.FREE_FALL -> {
                if (magnitude < config.freeFallThreshold) {
                    freeFallEnd = timestampMs
                    if (timestampMs - freeFallStart > 3000) reset()
                } else if (magnitude >= config.impactThreshold) {
                    state = State.POST_IMPACT
                    impactTime = timestampMs
                    window.clear()
                } else if (timestampMs - freeFallEnd > config.impactMaxWaitMs) {
                    reset()
                }
            }

            State.POST_IMPACT -> {
                val elapsed = timestampMs - impactTime
                if (elapsed < config.quietDelayMs) return false
                window.add(magnitude)
                if (elapsed >= config.quietDelayMs + config.stillnessWindowMs) {
                    val still = window.isNotEmpty() && stdDev(window) <= config.stillnessStdMax
                    window.clear()
                    if (still) {
                        state = State.COOLDOWN
                        cooldownUntil = timestampMs + config.cooldownMs
                        return true
                    }
                    reset()
                }
            }

            State.COOLDOWN -> Unit
        }
        return false
    }

    /** 重置状态机（不影响冷却时间）。 */
    fun reset() {
        state = State.MONITORING
        freeFallStart = -1L
        freeFallEnd = -1L
        window.clear()
    }

    private fun stdDev(values: List<Float>): Float {
        var sum = 0.0
        for (v in values) sum += v
        val mean = sum / values.size
        var sq = 0.0
        for (v in values) {
            val d = v - mean
            sq += d * d
        }
        return sqrt(sq / values.size).toFloat()
    }
}
