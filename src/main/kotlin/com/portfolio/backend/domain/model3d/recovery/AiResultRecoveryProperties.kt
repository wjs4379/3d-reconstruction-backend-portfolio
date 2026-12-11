package com.portfolio.backend.domain.model3d.recovery

import jakarta.validation.constraints.Min
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import org.springframework.validation.annotation.Validated

@Component
@Validated
@ConfigurationProperties("app.ai.result-recovery")
class AiResultRecoveryProperties {
    var enabled: Boolean = false
    var workerEnabled: Boolean = true
    @field:Min(1) var fixedDelayMs: Long = 5000
    @field:Min(0) var gracePeriodMs: Long? = null
    @field:Min(0) var reconstructionGracePeriodMs: Long? = null
    @field:Min(1) var pollIntervalMs: Long = 30000
    @field:Min(1) var leaseMs: Long = 60000
    @field:Min(1) var maxWaitMs: Long = 3600000
    @field:Min(1) var maxConsecutiveFailures: Int = 5
    @field:Min(1) var baseBackoffMs: Long = 5000
    @field:Min(1) var maxBackoffMs: Long = 300000
    @field:Min(1) var batchSize: Int = 2

    fun firstCheckDelayMs(phase: AiResultPhase): Long = when (phase) {
        AiResultPhase.ANALYZE -> gracePeriodMs ?: 60_000L
        AiResultPhase.RECONSTRUCT -> reconstructionGracePeriodMs ?: gracePeriodMs ?: 10_000L
    }
}
