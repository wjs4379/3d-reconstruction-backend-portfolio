package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.AiServerClient
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.stereotype.Component

@Component
class AiResultRecoveryWorker(
    private val tracker: AiResultRecoveryTracker,
    private val recovery: AiResultRecoveryService,
    private val ai: AiServerClient,
    private val properties: AiResultRecoveryProperties
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun processOnce(): Int {
        if (!properties.enabled) return 0
        tracker.discoverExisting()
        var checked = 0
        repeat(properties.batchSize.coerceAtMost(100)) {
            // Claim immediately before each GET, so later items do not wait out their leases in a local queue.
            val task = recovery.claimBatch(1).firstOrNull() ?: return@repeat
            checked += 1
            try {
                val result = ai.getRoom(task.aiRoomId)
                recovery.applyResult(task, result)
            } catch (failure: Exception) {
                try { recovery.markFailure(task, failure) } catch (_: Exception) {
                    // An expired lease recovers an interrupted DB write on the next run.
                    log.warn("AI result recovery write failed; keeping lease. recoveryId={}, modelId={}", task.id, task.modelId)
                }
            }
        }
        return checked
    }
}

@Component
@ConditionalOnProperty(prefix = "app.ai.result-recovery", name = ["enabled", "worker-enabled"], havingValue = "true")
class AiResultRecoverySchedule(private val worker: AiResultRecoveryWorker) {
    @Scheduled(fixedDelayString = "\${app.ai.result-recovery.fixed-delay-ms:5000}", scheduler = "aiResultRecoveryScheduler")
    fun scheduled() { worker.processOnce() }
}

@Configuration
@ConditionalOnProperty(prefix = "app.ai.result-recovery", name = ["enabled", "worker-enabled"], havingValue = "true")
class AiResultRecoverySchedulingConfiguration {
    // Keep Outbox scheduling independent from slow result HTTP GETs.
    @Bean("taskScheduler")
    @ConditionalOnMissingBean(name = ["taskScheduler"])
    fun taskScheduler() = ThreadPoolTaskScheduler().apply {
        poolSize = 1; setThreadNamePrefix("backend-schedule-")
    }

    @Bean("aiResultRecoveryScheduler")
    fun aiResultRecoveryScheduler() = ThreadPoolTaskScheduler().apply {
        poolSize = 1; setThreadNamePrefix("ai-result-recovery-")
    }
}
