package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.ModelStatus
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.LocalDateTime

enum class AiResultPhase {
    ANALYZE,
    RECONSTRUCT;

    fun expectedStatus(): ModelStatus = when (this) {
        ANALYZE -> ModelStatus.ANALYZING
        RECONSTRUCT -> ModelStatus.RECONSTRUCTING
    }
}

enum class AiResultRecoveryStatus { WAITING, CHECKING, RESOLVED, EXHAUSTED }

/** Durable result lookup progress, separate from the state of the actual AI computation. */
@Entity
@Table(
    name = "ai_result_recovery",
    uniqueConstraints = [UniqueConstraint(name = "uk_ai_recovery_model_phase", columnNames = ["model_id", "phase"])],
    indexes = [
        Index(name = "idx_ai_recovery_ready", columnList = "status,next_check_at,id"),
        Index(name = "idx_ai_recovery_lease", columnList = "status,locked_until,id")
    ]
)
class AiResultRecovery(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "model_id", nullable = false, updatable = false)
    val modelId: Long,

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, updatable = false, length = 20)
    val phase: AiResultPhase,

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 20)
    var status: AiResultRecoveryStatus = AiResultRecoveryStatus.WAITING,

    @Column(name = "check_count", nullable = false)
    var checkCount: Int = 0,

    @Column(name = "consecutive_failures", nullable = false)
    var consecutiveFailures: Int = 0,

    @Column(name = "next_check_at", nullable = false)
    var nextCheckAt: LocalDateTime,

    @Column(name = "deadline_at", nullable = false)
    var deadlineAt: LocalDateTime,

    @Column(name = "lock_token", length = 64)
    var lockToken: String? = null,

    @Column(name = "locked_until")
    var lockedUntil: LocalDateTime? = null,

    @Column(name = "last_error_code", length = 100)
    var lastErrorCode: String? = null,

    @Column(name = "last_error", length = 500)
    var lastError: String? = null,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: LocalDateTime,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: LocalDateTime
)
