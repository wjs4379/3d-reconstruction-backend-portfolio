package com.portfolio.backend.domain.model3d.recovery

import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime
import java.util.Optional

interface AiResultRecoveryRepository : JpaRepository<AiResultRecovery, Long> {
    fun findByModelIdAndPhase(modelId: Long, phase: AiResultPhase): Optional<AiResultRecovery>

    // Atomic insert avoids absent-row gap-lock upgrades when different models are registered concurrently.
    // The duplicate branch deliberately preserves an existing lease, failures and retry deadline.
    @Modifying(flushAutomatically = true)
    @Query(value = """
        INSERT INTO ai_result_recovery
            (model_id, phase, status, check_count, consecutive_failures, next_check_at, deadline_at, created_at, updated_at)
        VALUES (:modelId, :phase, 'WAITING', 0, 0, :nextCheckAt, :deadlineAt, :now, :now)
        ON DUPLICATE KEY UPDATE model_id = model_id
    """, nativeQuery = true)
    fun registerIfAbsent(@Param("modelId") modelId: Long, @Param("phase") phase: String,
        @Param("nextCheckAt") nextCheckAt: LocalDateTime, @Param("deadlineAt") deadlineAt: LocalDateTime,
        @Param("now") now: LocalDateTime): Int

    fun findTopByModelIdOrderByIdDesc(modelId: Long): Optional<AiResultRecovery>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select recovery from AiResultRecovery recovery where recovery.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): Optional<AiResultRecovery>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        """
        select recovery from AiResultRecovery recovery
         where (recovery.status = :waitingStatus and recovery.nextCheckAt <= :now)
            or (recovery.status = :checkingStatus and recovery.lockedUntil <= :now)
         order by recovery.nextCheckAt, recovery.id
        """
    )
    fun findReadyForUpdate(
        @Param("waitingStatus") waitingStatus: AiResultRecoveryStatus,
        @Param("checkingStatus") checkingStatus: AiResultRecoveryStatus,
        @Param("now") now: LocalDateTime,
        pageable: Pageable
    ): List<AiResultRecovery>
}
