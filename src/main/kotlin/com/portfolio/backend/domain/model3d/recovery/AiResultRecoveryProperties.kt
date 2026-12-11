package com.portfolio.backend.domain.model3d.recovery

import jakarta.validation.constraints.Min
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import org.springframework.validation.annotation.Validated
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit.MILLIS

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
    @field:Min(0) var reconstructionRecheckMs: Long = 5_000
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

    /** One extra GET inside the first regular interval, only for an on-time reconstruction. */
    fun nextPendingCheckAt(task: AiResultRecovery, scheduledAt: LocalDateTime?, now: LocalDateTime): LocalDateTime {
        val regular = now.plus(pollIntervalMs, MILLIS)
        val early = reconstructionRecheckMs
        if (task.phase != AiResultPhase.RECONSTRUCT || scheduledAt == null || task.consecutiveFailures != 0 ||
            early < fixedDelayMs || early > pollIntervalMs / 2) return regular

        // Registration, follow-up and lease times are persisted. A manual resume is due immediately.
        if (task.checkCount == 1 && scheduledAt.isEqual(task.createdAt) &&
            now.isBefore(task.nextCheckAt.plus(early, MILLIS))) {
            return now.plus(early, MILLIS)
        }
        if (task.checkCount == 2 && task.nextCheckAt.isEqual(scheduledAt.plus(early, MILLIS))) {
            val originalDue = scheduledAt.plus(pollIntervalMs, MILLIS)
            if (now.isBefore(originalDue)) return maxOf(originalDue, now.plus(fixedDelayMs, MILLIS))
        }
        return regular
    }
}
