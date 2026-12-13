package com.portfolio.backend.domain.model3d

import com.portfolio.backend.domain.model3d.recovery.AiResultPhase
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.util.Optional

// Retry checks need only the outcome, not the potentially large room geometry.
data class AiDeliveryState(
    val aiRoomId: String,
    val status: ModelStatus,
    val failureOrigin: ModelFailureOrigin?,
    val failurePhase: AiResultPhase?
)

@Repository
interface Room3DModelRepository : JpaRepository<Room3DModel, Long> {
    // 특정 방(Room)에 링크된 3D 모델 정보를 가져올 때 쓸 거야
    fun findByRoomId(roomId: Long): Optional<Room3DModel>

    fun findTopByRoomIdOrderByUploadedAtDesc(roomId: Long): Optional<Room3DModel>

    fun findByAiRoomId(aiRoomId: String): Optional<Room3DModel>

    fun findByAiRoomIdInAndSourceTypeNot(
        aiRoomIds: Collection<String>,
        sourceType: ModelSourceType
    ): List<AiDeliveryState>

    fun findTop100ByRoomIdOrderByUploadedAtDescIdDesc(roomId: Long): List<Room3DModel>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findFirstByRoomIdOrderByUploadedAtDesc(roomId: Long): Optional<Room3DModel>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByIdAndRoomId(id: Long, roomId: Long): Optional<Room3DModel>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select model from Room3DModel model where model.aiRoomId = :aiRoomId")
    fun findByAiRoomIdForUpdate(
        @Param("aiRoomId") aiRoomId: String
    ): Optional<Room3DModel>

    @Query(
        """
        select model from Room3DModel model
         where model.status = :status
           and model.sourceType <> com.portfolio.backend.domain.model3d.ModelSourceType.MANUAL_UPLOAD
           and not exists (
               select recovery.id from AiResultRecovery recovery
                where recovery.modelId = model.id and recovery.phase = :phase
           )
         order by model.uploadedAt, model.id
        """
    )
    fun findModelsMissingRecovery(
        @Param("status") status: ModelStatus,
        @Param("phase") phase: AiResultPhase,
        pageable: Pageable
    ): List<Room3DModel>

    @Query(
        """
        select model from Room3DModel model
         where model.status = com.portfolio.backend.domain.model3d.ModelStatus.FAILED
           and model.failureOrigin = com.portfolio.backend.domain.model3d.ModelFailureOrigin.DISPATCH
           and model.failurePhase = :phase
           and model.sourceType <> com.portfolio.backend.domain.model3d.ModelSourceType.MANUAL_UPLOAD
           and not exists (
               select recovery.id from AiResultRecovery recovery
                where recovery.modelId = model.id and recovery.phase = :phase
           )
         order by model.uploadedAt, model.id
        """
    )
    fun findDispatchFailuresMissingRecovery(
        @Param("phase") phase: AiResultPhase,
        pageable: Pageable
    ): List<Room3DModel>

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(
        """
        update Room3DModel model
           set model.status = :failedStatus,
               model.failureOrigin = :failureOrigin,
               model.failurePhase = :failurePhase,
               model.roomData = coalesce(model.roomData, :errorRoomData)
         where model.aiRoomId = :aiRoomId
           and model.status = :expectedStatus
        """
    )
    fun markFailedIfCurrentStatus(
        @Param("aiRoomId") aiRoomId: String,
        @Param("expectedStatus") expectedStatus: ModelStatus,
        @Param("failedStatus") failedStatus: ModelStatus,
        @Param("errorRoomData") errorRoomData: String,
        @Param("failureOrigin") failureOrigin: ModelFailureOrigin = ModelFailureOrigin.DISPATCH,
        @Param("failurePhase") failurePhase: AiResultPhase =
            if (expectedStatus == ModelStatus.RECONSTRUCTING) AiResultPhase.RECONSTRUCT else AiResultPhase.ANALYZE
    ): Int

}
