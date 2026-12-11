package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.ModelFailureOrigin
import com.portfolio.backend.domain.model3d.ModelSourceType
import com.portfolio.backend.domain.model3d.ModelStatus
import com.portfolio.backend.domain.model3d.Room3DModel
import com.portfolio.backend.domain.model3d.Room3DModelRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDateTime

data class AiResultRecoveryView(
    val phase: AiResultPhase,
    val status: AiResultRecoveryStatus,
    val checkCount: Int,
    val consecutiveFailures: Int,
    val lastErrorCode: String?,
    val message: String?,
    val nextCheckAt: LocalDateTime?
)

internal fun Room3DModel.awaitingResult(phase: AiResultPhase): Boolean =
    sourceType != ModelSourceType.MANUAL_UPLOAD &&
        (status == phase.expectedStatus() ||
            (status == ModelStatus.FAILED && failureOrigin == ModelFailureOrigin.DISPATCH && failurePhase == phase))

/** No HTTP here: tracking joins the caller's model/outbox transaction. */
@Service
class AiResultRecoveryTracker(
    private val tasks: AiResultRecoveryRepository,
    private val models: Room3DModelRepository,
    private val properties: AiResultRecoveryProperties,
    private val clock: Clock
) {
    @Transactional
    fun track(model: Room3DModel, phase: AiResultPhase) {
        if (!properties.enabled || !model.awaitingResult(phase)) return
        // Serialize discovery with API-triggered registration on the same model.
        val locked = models.findByAiRoomIdForUpdate(model.aiRoomId).orElseThrow()
        if (!locked.awaitingResult(phase)) return
        val now = LocalDateTime.now(clock)
        tasks.registerIfAbsent(requireNotNull(locked.id), phase.name,
            now.plusNanos(properties.firstCheckDelayMs(phase) * 1_000_000),
            now.plusNanos(properties.maxWaitMs * 1_000_000), now)
    }

    @Transactional
    fun discoverExisting() {
        if (!properties.enabled) return
        val page = PageRequest.of(0, properties.batchSize.coerceAtMost(100))
        for (phase in AiResultPhase.entries) {
            models.findModelsMissingRecovery(phase.expectedStatus(), phase, page).forEach { track(it, phase) }
            // Unknown legacy failures and explicit AI failures are deliberately excluded.
            models.findDispatchFailuresMissingRecovery(phase, page).forEach { track(it, phase) }
        }
    }

    /** Explicit manual retry only; ordinary GET/polling never resets exhausted work. */
    @Transactional
    fun resume(model: Room3DModel) {
        if (!properties.enabled) return
        val phase = when (model.status) {
            ModelStatus.ANALYZING -> AiResultPhase.ANALYZE
            ModelStatus.RECONSTRUCTING -> AiResultPhase.RECONSTRUCT
            ModelStatus.FAILED -> model.failurePhase?.takeIf { model.failureOrigin == ModelFailureOrigin.DISPATCH }
            else -> null
        } ?: return
        val existing = tasks.findByModelIdAndPhase(requireNotNull(model.id), phase).orElse(null)
        if (existing == null) { track(model, phase); return }
        val task = tasks.findByIdForUpdate(requireNotNull(existing.id)).orElseThrow()
        if (task.status != AiResultRecoveryStatus.EXHAUSTED) return
        val now = LocalDateTime.now(clock)
        task.status = AiResultRecoveryStatus.WAITING
        task.consecutiveFailures = 0
        task.nextCheckAt = now
        task.deadlineAt = now.plusNanos(properties.maxWaitMs * 1_000_000)
        task.lockToken = null
        task.lockedUntil = null
        task.lastErrorCode = null
        task.lastError = null
        task.updatedAt = now
    }

    @Transactional(readOnly = true)
    fun view(model: Room3DModel): AiResultRecoveryView? {
        val task = tasks.findTopByModelIdOrderByIdDesc(requireNotNull(model.id)).orElse(null) ?: return null
        // A late webhook can complete the stage even after automatic lookup stopped.
        val status = if (model.awaitingResult(task.phase)) task.status else AiResultRecoveryStatus.RESOLVED
        return AiResultRecoveryView(task.phase, status, task.checkCount, task.consecutiveFailures,
            task.lastErrorCode.takeUnless { status == AiResultRecoveryStatus.RESOLVED },
            task.lastError.takeUnless { status == AiResultRecoveryStatus.RESOLVED },
            task.nextCheckAt.takeIf { status == AiResultRecoveryStatus.WAITING })
    }
}
