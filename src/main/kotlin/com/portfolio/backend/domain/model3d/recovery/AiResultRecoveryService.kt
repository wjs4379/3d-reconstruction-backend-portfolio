package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.AiRoomResponseDto
import com.portfolio.backend.domain.model3d.Room3DModelRepository
import com.portfolio.backend.domain.model3d.Room3DModelService
import com.portfolio.backend.domain.model3d.outbox.OutboxEventRepository
import com.portfolio.backend.domain.model3d.outbox.OutboxEventType
import com.portfolio.backend.domain.model3d.outbox.OutboxStatus
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.time.Clock
import java.time.LocalDateTime
import java.util.UUID

data class ClaimedAiResultRecovery(
    val id: Long, val modelId: Long, val aiRoomId: String,
    val phase: AiResultPhase, val lockToken: String, val scheduledAt: LocalDateTime?
)

/** Claims and applies are short transactions. AI HTTP never runs inside either. */
@Service
class AiResultRecoveryService(
    private val tasks: AiResultRecoveryRepository,
    private val models: Room3DModelRepository,
    private val outbox: OutboxEventRepository,
    private val pipeline: Room3DModelService,
    private val properties: AiResultRecoveryProperties,
    private val clock: Clock
) {
    @Transactional
    fun claimBatch(): List<ClaimedAiResultRecovery> = claimBatch(properties.batchSize)

    @Transactional
    fun claimBatch(batchSize: Int): List<ClaimedAiResultRecovery> {
        if (!properties.enabled) return emptyList()
        val dueAt = LocalDateTime.now(clock)
        val ready = tasks.findReadyForUpdate(AiResultRecoveryStatus.WAITING, AiResultRecoveryStatus.CHECKING,
            dueAt, PageRequest.of(0, batchSize.coerceIn(1, 100)))
        val now = LocalDateTime.now(clock)
        return ready.mapNotNull { task ->
            val model = models.findById(task.modelId).orElse(null)
            when {
                model == null || !model.awaitingResult(task.phase) -> { resolve(task, now); null }
                !now.isBefore(task.deadlineAt) -> { exhaust(task, "AI_RESULT_TIMEOUT", "AI 결과 확인 시간이 초과되었습니다. 상태 확인으로 다시 시도할 수 있습니다.", now); null }
                outbox.existsByAggregateIdAndEventTypeAndStatusIn(model.aiRoomId,
                    if (task.phase == AiResultPhase.ANALYZE) OutboxEventType.AI_ANALYZE else OutboxEventType.AI_CORRECTION_RECONSTRUCT,
                    listOf(OutboxStatus.PENDING, OutboxStatus.PROCESSING)) -> {
                    task.status = AiResultRecoveryStatus.WAITING
                    task.nextCheckAt = now.plusNanos(properties.pollIntervalMs * 1_000_000)
                    task.lockToken = null; task.lockedUntil = null; task.updatedAt = now
                    null
                }
                else -> {
                    val token = UUID.randomUUID().toString()
                    // Capture the scheduling instant before the lease overwrites updatedAt.
                    val scheduledAt = task.updatedAt.takeIf { task.status == AiResultRecoveryStatus.WAITING }
                    task.status = AiResultRecoveryStatus.CHECKING
                    task.lockToken = token
                    task.lockedUntil = now.plusNanos(properties.leaseMs * 1_000_000)
                    task.checkCount += 1
                    task.updatedAt = now
                    ClaimedAiResultRecovery(requireNotNull(task.id), task.modelId, model.aiRoomId, task.phase, token, scheduledAt)
                }
            }
        }
    }

    @Transactional
    fun applyResult(claimed: ClaimedAiResultRecovery, result: AiRoomResponseDto): Boolean {
        val model = models.findByAiRoomIdForUpdate(claimed.aiRoomId).orElse(null)
        val task = owned(claimed) ?: return false
        val now = LocalDateTime.now(clock)
        if (model == null || model.id != claimed.modelId || !model.awaitingResult(claimed.phase)) {
            resolve(task, now); return false
        }
        pipeline.validateRecoveryResult(claimed.aiRoomId, claimed.phase, result)
        pipeline.applyRefreshedAiResult(model, result)
        if (!model.awaitingResult(claimed.phase)) resolve(task, now) else {
            task.status = AiResultRecoveryStatus.WAITING
            task.nextCheckAt = properties.nextPendingCheckAt(task, claimed.scheduledAt, now)
            task.lockToken = null; task.lockedUntil = null; task.updatedAt = now
        }
        task.consecutiveFailures = 0
        task.lastErrorCode = null; task.lastError = null
        return true
    }

    @Transactional
    fun markFailure(claimed: ClaimedAiResultRecovery, failure: Throwable): Boolean {
        val task = owned(claimed) ?: return false
        val now = LocalDateTime.now(clock)
        val model = models.findById(claimed.modelId).orElse(null)
        if (model == null || !model.awaitingResult(claimed.phase)) { resolve(task, now); return false }
        val http = generateSequence(failure) { it.cause }.filterIsInstance<WebClientResponseException>().firstOrNull()?.statusCode?.value()
        val permanent = http != null && http in 400..499 && http !in listOf(404, 408, 429)
        val code = when {
            http == 401 || http == 403 -> "AI_RESULT_ACCESS_DENIED"
            http == 404 -> "AI_RESULT_NOT_FOUND"
            http != null -> "AI_RESULT_HTTP_ERROR"
            generateSequence(failure) { it.cause }.any { it is IllegalArgumentException } -> "AI_RESULT_INVALID"
            else -> "AI_RESULT_UNAVAILABLE"
        }
        // Never persist raw exception text: HTTP diagnostics can include credentials/URLs.
        val message = when (code) {
            "AI_RESULT_ACCESS_DENIED" -> "AI 서버가 결과 조회를 거절했습니다. 서비스 인증 설정을 확인해 주세요."
            "AI_RESULT_NOT_FOUND" -> "AI 서버에서 해당 작업을 찾지 못했습니다."
            "AI_RESULT_INVALID" -> "AI 결과의 작업 ID 또는 좌표 형식이 올바르지 않습니다."
            else -> "AI 결과 조회에 실패했습니다${http?.let { " (HTTP $it)" } ?: ""}."
        }
        task.consecutiveFailures += 1
        if (permanent || task.consecutiveFailures >= properties.maxConsecutiveFailures || !now.isBefore(task.deadlineAt)) {
            exhaust(task, code, message, now)
        } else {
            val multiplier = 1L shl (task.consecutiveFailures - 1).coerceIn(0, 20)
            val delay = runCatching { Math.multiplyExact(properties.baseBackoffMs, multiplier) }
                .getOrDefault(Long.MAX_VALUE).coerceAtMost(properties.maxBackoffMs)
            task.status = AiResultRecoveryStatus.WAITING
            task.nextCheckAt = now.plusNanos(delay * 1_000_000)
            task.lastErrorCode = code; task.lastError = message
            task.lockToken = null; task.lockedUntil = null; task.updatedAt = now
        }
        // Lookup failure is not evidence that GPU computation failed. Accept late callbacks.
        return true
    }

    private fun owned(claimed: ClaimedAiResultRecovery): AiResultRecovery? {
        val task = tasks.findByIdForUpdate(claimed.id).orElse(null) ?: return null
        val now = LocalDateTime.now(clock)
        return task.takeIf { it.status == AiResultRecoveryStatus.CHECKING && it.lockToken == claimed.lockToken &&
            it.modelId == claimed.modelId && it.phase == claimed.phase && it.lockedUntil?.isAfter(now) == true }
    }

    private fun resolve(task: AiResultRecovery, now: LocalDateTime) {
        task.status = AiResultRecoveryStatus.RESOLVED
        task.lockToken = null; task.lockedUntil = null; task.updatedAt = now
    }

    private fun exhaust(task: AiResultRecovery, code: String, message: String, now: LocalDateTime) {
        task.status = AiResultRecoveryStatus.EXHAUSTED
        task.lastErrorCode = code; task.lastError = message
        task.lockToken = null; task.lockedUntil = null; task.updatedAt = now
    }
}
