package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.AiRoomResponseDto
import com.portfolio.backend.domain.model3d.AiServerClient
import com.portfolio.backend.domain.model3d.EdgeDto
import com.portfolio.backend.domain.model3d.ModelFailureOrigin
import com.portfolio.backend.domain.model3d.ModelSourceType
import com.portfolio.backend.domain.model3d.ModelStatus
import com.portfolio.backend.domain.model3d.Room3DModel
import com.portfolio.backend.domain.model3d.Room3DModelRepository
import com.portfolio.backend.domain.model3d.VertexDto
import com.portfolio.backend.domain.property.Property
import com.portfolio.backend.domain.property.PropertyRepository
import com.portfolio.backend.domain.room.Room
import com.portfolio.backend.domain.room.RoomRepository
import com.portfolio.backend.domain.user.User
import com.portfolio.backend.domain.user.UserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Exercises durable lookup and DB updates without a browser or an actual GPU server. */
@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:ai_result_recovery_integration;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "app.ai.result-recovery.enabled=true",
    "app.ai.result-recovery.worker-enabled=false",
    "app.ai.result-recovery.grace-period-ms=0",
    "app.ai.result-recovery.poll-interval-ms=1000",
    "app.ai.result-recovery.lease-ms=10000",
    "app.ai.result-recovery.max-consecutive-failures=3",
    "app.ai.result-recovery.base-backoff-ms=1000",
    "app.ai.result-recovery.max-backoff-ms=5000",
    "app.ai.result-recovery.max-wait-ms=3600000",
    "app.ai.result-recovery.batch-size=4"
])
class AiResultRecoveryIntegrationTest @Autowired constructor(
    private val worker: AiResultRecoveryWorker,
    private val service: AiResultRecoveryService,
    private val tracker: AiResultRecoveryTracker,
    private val recoveries: AiResultRecoveryRepository,
    private val models: Room3DModelRepository,
    private val rooms: RoomRepository,
    private val properties: PropertyRepository,
    private val users: UserRepository
) {
    @field:MockitoBean private lateinit var ai: AiServerClient
    @field:MockitoBean private lateinit var clock: Clock

    private var now: Instant = Instant.parse("2026-12-03T00:00:00Z")

    @BeforeEach
    fun isolateDatabaseAndClock() {
        recoveries.deleteAllInBatch()
        models.deleteAllInBatch()
        rooms.deleteAllInBatch()
        properties.deleteAllInBatch()
        users.deleteAllInBatch()
        now = Instant.parse("2026-12-03T00:00:00Z")
        Mockito.`when`(clock.instant()).thenAnswer { now }
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
    }

    @Test
    fun `분석 완료 통지가 없어도 Worker가 원격 조회와 DB 반영을 수행한다`() {
        val model = model(ModelStatus.ANALYZING)
        tracker.track(model, AiResultPhase.ANALYZE)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Remote lookup must not hold a DB transaction")
            analyzed(model)
        }

        worker.processOnce()

        val stored = stored(model)
        assertEquals(ModelStatus.WAITING_FOR_CORRECTION, stored.status)
        assertTrue(stored.roomData.orEmpty().contains("aiVertices"))
        assertTrue(stored.roomData.orEmpty().contains("aiEdges"))
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.ANALYZE).status)
        Mockito.verify(ai).getRoom(model.aiRoomId)
    }

    @Test
    fun `재구성 결과를 회수해도 GLB 저장 전에는 SUCCESS가 아니다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(reconstructed(model))

        worker.processOnce()

        val stored = stored(model)
        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, stored.status)
        assertNull(stored.modelUrl)
        assertTrue(stored.roomData.orEmpty().contains("finalVertices"))
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.RECONSTRUCT).status)
    }

    @Test
    fun `정상 GPU 처리 대기는 통신 오류 재시도 한도를 소진하지 않는다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(AiRoomResponseDto(id = model.aiRoomId, status = "reconstructing"))

        repeat(6) {
            worker.processOnce()
            val recovery = recovery(model, AiResultPhase.RECONSTRUCT)
            assertEquals(AiResultRecoveryStatus.WAITING, recovery.status)
            assertEquals(0, recovery.consecutiveFailures)
            moveTo(recovery.nextCheckAt)
        }

        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)
        assertEquals(6, recovery(model, AiResultPhase.RECONSTRUCT).checkCount)
        Mockito.verify(ai, Mockito.times(6)).getRoom(model.aiRoomId)
    }

    @Test
    fun `403 조회 거절은 회수만 종료하고 늦은 정상 callback 가능성을 보존한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenThrow(httpFailure(403))

        worker.processOnce()
        val failed = recovery(model, AiResultPhase.RECONSTRUCT)
        assertEquals(AiResultRecoveryStatus.EXHAUSTED, failed.status)
        assertNotNull(failed.lastErrorCode)
        assertNotNull(failed.lastError)
        assertEquals(1, failed.consecutiveFailures)
        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)

        tracker.track(stored(model), AiResultPhase.RECONSTRUCT)
        assertEquals(AiResultRecoveryStatus.EXHAUSTED, recovery(model, AiResultPhase.RECONSTRUCT).status)
        assertEquals(1, recovery(model, AiResultPhase.RECONSTRUCT).consecutiveFailures)
        now = now.plusSeconds(600)
        worker.processOnce()
        Mockito.verify(ai, Mockito.times(1)).getRoom(model.aiRoomId)
    }

    @Test
    fun `계속되는 503은 DB backoff 후 정해진 연속 실패 한도에서 멈춘다`() {
        val model = model(ModelStatus.ANALYZING)
        tracker.track(model, AiResultPhase.ANALYZE)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenThrow(httpFailure(503))

        repeat(3) { index ->
            worker.processOnce()
            val recovery = recovery(model, AiResultPhase.ANALYZE)
            assertEquals(index + 1, recovery.consecutiveFailures)
            if (index < 2) {
                assertEquals(AiResultRecoveryStatus.WAITING, recovery.status)
                assertTrue(recovery.nextCheckAt.isAfter(LocalDateTime.ofInstant(now, ZoneOffset.UTC)))
                moveTo(recovery.nextCheckAt)
            }
        }

        val failed = recovery(model, AiResultPhase.ANALYZE)
        assertEquals(AiResultRecoveryStatus.EXHAUSTED, failed.status)
        assertNotNull(failed.lastErrorCode)
        assertEquals(ModelStatus.ANALYZING, stored(model).status)
        now = now.plusSeconds(600)
        worker.processOnce()
        Mockito.verify(ai, Mockito.times(3)).getRoom(model.aiRoomId)
    }

    @Test
    fun `완료 문자열만 있고 최종 좌표가 없으면 기존 좌표와 진행 상태를 보존한다`() {
        val model = model(ModelStatus.RECONSTRUCTING).also {
            it.roomData = "{\"marker\":\"original-analysis\"}"
            models.saveAndFlush(it)
        }
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(AiRoomResponseDto(id = model.aiRoomId, status = "completed"))

        worker.processOnce()

        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)
        assertEquals("{\"marker\":\"original-analysis\"}", stored(model).roomData)
        val recovery = recovery(model, AiResultPhase.RECONSTRUCT)
        assertEquals(AiResultRecoveryStatus.WAITING, recovery.status)
        assertEquals(1, recovery.consecutiveFailures)
        assertNotNull(recovery.lastErrorCode)
    }

    @Test
    fun `다른 AI 작업 ID의 결과는 현재 모델에 적용하지 않는다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(reconstructed(model).copy(id = UUID.randomUUID().toString()))

        worker.processOnce()

        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)
        assertNull(stored(model).roomData)
        assertEquals(1, recovery(model, AiResultPhase.RECONSTRUCT).consecutiveFailures)
    }

    @Test
    fun `이미 저장 완료한 모델은 AI 조회 없이 회수 행만 종료한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        model.status = ModelStatus.SUCCESS
        model.modelUrl = "/api/v2/media/assets/99/content"
        model.roomData = "{\"marker\":\"saved-model\"}"
        models.saveAndFlush(model)

        worker.processOnce()

        assertEquals(ModelStatus.SUCCESS, stored(model).status)
        assertEquals("/api/v2/media/assets/99/content", stored(model).modelUrl)
        assertEquals("{\"marker\":\"saved-model\"}", stored(model).roomData)
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.RECONSTRUCT).status)
        Mockito.verifyNoInteractions(ai)
    }

    @Test
    fun `조회 중 완료된 모델은 도착이 늦은 조회 결과로 덮어쓰지 않는다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        val claim = service.claimBatch().single()
        model.status = ModelStatus.SUCCESS
        model.modelUrl = "/api/v2/media/assets/100/content"
        model.roomData = "{\"marker\":\"newer-result\"}"
        models.saveAndFlush(model)

        assertFalse(service.applyResult(claim, reconstructed(model)))

        assertEquals(ModelStatus.SUCCESS, stored(model).status)
        assertEquals("{\"marker\":\"newer-result\"}", stored(model).roomData)
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.RECONSTRUCT).status)
    }

    @Test
    fun `lease 만료 후 재선점하면 이전 Worker token의 결과 반영을 거절한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        val previous = service.claimBatch().single()
        now = now.plusSeconds(11)
        val current = service.claimBatch().single()
        assertNotEquals(previous.lockToken, current.lockToken)

        assertFalse(service.applyResult(previous, reconstructed(model)))
        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)
        assertTrue(service.applyResult(current, reconstructed(model)))
        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, stored(model).status)
    }

    @Test
    fun `전송 실패가 명시된 작업은 AI가 보존한 완료 결과로 복구할 수 있다`() {
        val model = model(ModelStatus.FAILED).also {
            it.failureOrigin = ModelFailureOrigin.DISPATCH
            it.failurePhase = AiResultPhase.RECONSTRUCT
            models.saveAndFlush(it)
        }
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(reconstructed(model))

        worker.processOnce()

        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, stored(model).status)
        assertNull(stored(model).failureOrigin)
        assertNull(stored(model).failurePhase)
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.RECONSTRUCT).status)
    }

    @Test
    fun `실패 출처가 없거나 AI 계산 실패로 끝난 작업은 자동 부활시키지 않는다`() {
        val unknownFailure = model(ModelStatus.FAILED)
        val aiFailure = model(ModelStatus.FAILED).also {
            it.failureOrigin = ModelFailureOrigin.AI
            it.failurePhase = AiResultPhase.RECONSTRUCT
            models.saveAndFlush(it)
        }
        val manual = model(ModelStatus.ANALYZING, sourceType = ModelSourceType.MANUAL_UPLOAD)

        worker.processOnce()

        assertEquals(ModelStatus.FAILED, stored(unknownFailure).status)
        assertEquals(ModelStatus.FAILED, stored(aiFailure).status)
        assertEquals(ModelStatus.ANALYZING, stored(manual).status)
        assertEquals(0L, recoveries.count())
        Mockito.verifyNoInteractions(ai)
    }

    @Test
    fun `단계별 중복 등록과 재시작 발견은 같은 회수 행을 중복 생성하지 않는다`() {
        val model = model(ModelStatus.ANALYZING)
        tracker.track(model, AiResultPhase.ANALYZE)
        tracker.track(model, AiResultPhase.ANALYZE)
        tracker.discoverExisting()
        assertEquals(1L, recoveries.count())
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(analyzed(model))
        worker.processOnce()

        val reconstructing = stored(model).also { it.status = ModelStatus.RECONSTRUCTING; models.saveAndFlush(it) }
        tracker.track(reconstructing, AiResultPhase.RECONSTRUCT)
        tracker.track(reconstructing, AiResultPhase.RECONSTRUCT)
        tracker.discoverExisting()
        assertEquals(2L, recoveries.count())
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(reconstructed(model))
        worker.processOnce()

        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, stored(model).status)
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.ANALYZE).status)
        assertEquals(AiResultRecoveryStatus.RESOLVED, recovery(model, AiResultPhase.RECONSTRUCT).status)
    }

    @Test
    fun `회수 기록이 없는 기존 진행 작업도 발견해 프론트 없이 결과를 복구한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        assertEquals(0L, recoveries.count())
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(reconstructed(model))

        worker.processOnce()
        worker.processOnce()

        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, stored(model).status)
        assertEquals(1L, recoveries.count())
        Mockito.verify(ai, Mockito.times(1)).getRoom(model.aiRoomId)
    }

    @Test
    fun `정상 진행 응답이라도 최대 관측 기간을 넘으면 자동 조회를 중단한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenReturn(AiRoomResponseDto(id = model.aiRoomId, status = "reconstructing"))
        worker.processOnce()
        now = now.plusSeconds(3601)

        worker.processOnce()

        assertEquals(AiResultRecoveryStatus.EXHAUSTED, recovery(model, AiResultPhase.RECONSTRUCT).status)
        assertNotNull(recovery(model, AiResultPhase.RECONSTRUCT).lastErrorCode)
        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)
        Mockito.verify(ai, Mockito.times(1)).getRoom(model.aiRoomId)
    }

    @Test
    fun `조회 거절 원인을 해결한 뒤 명시적으로 재개하면 같은 AI 작업의 결과를 회수한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenThrow(httpFailure(403))
        worker.processOnce()
        val firstRecoveryId = recovery(model, AiResultPhase.RECONSTRUCT).id

        Mockito.doReturn(reconstructed(model)).`when`(ai).getRoom(model.aiRoomId)
        tracker.resume(stored(model))
        worker.processOnce()

        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, stored(model).status)
        val resumed = recovery(model, AiResultPhase.RECONSTRUCT)
        assertEquals(firstRecoveryId, resumed.id)
        assertEquals(AiResultRecoveryStatus.RESOLVED, resumed.status)
        assertEquals(0, resumed.consecutiveFailures)
        Mockito.verify(ai, Mockito.times(2)).getRoom(model.aiRoomId)
        Mockito.verifyNoMoreInteractions(ai)
    }

    @Test
    fun `정상 진행 응답을 받으면 이전 통신 오류의 연속 실패 횟수를 초기화한다`() {
        val model = model(ModelStatus.RECONSTRUCTING)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenThrow(httpFailure(503))
        worker.processOnce()
        moveTo(recovery(model, AiResultPhase.RECONSTRUCT).nextCheckAt)

        Mockito.doReturn(AiRoomResponseDto(id = model.aiRoomId, status = "reconstructing")).`when`(ai).getRoom(model.aiRoomId)
        worker.processOnce()
        assertEquals(0, recovery(model, AiResultPhase.RECONSTRUCT).consecutiveFailures)
        moveTo(recovery(model, AiResultPhase.RECONSTRUCT).nextCheckAt)

        Mockito.`when`(ai.getRoom(model.aiRoomId)).thenThrow(httpFailure(503))
        worker.processOnce()

        val waiting = recovery(model, AiResultPhase.RECONSTRUCT)
        assertEquals(AiResultRecoveryStatus.WAITING, waiting.status)
        assertEquals(1, waiting.consecutiveFailures)
        assertEquals(ModelStatus.RECONSTRUCTING, stored(model).status)
    }

    private fun model(status: ModelStatus, sourceType: ModelSourceType = ModelSourceType.AI_PIPELINE): Room3DModel {
        val suffix = UUID.randomUUID().toString()
        val property = properties.saveAndFlush(Property(title = "Recovery $suffix", address = "Seoul"))
        val owner = users.saveAndFlush(User(email = "recovery-$suffix@example.com", name = "Recovery owner", provider = "LOCAL", providerId = suffix, role = "HOST"))
        val room = rooms.saveAndFlush(Room(property = property, owner = owner, roomName = "Recovery room", pricePerNight = 10000, maxGuests = 2))
        return models.saveAndFlush(Room3DModel(room = room, sourceType = sourceType, status = status, uploadedAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC)))
    }

    private fun stored(model: Room3DModel): Room3DModel = models.findById(requireNotNull(model.id)).orElseThrow()

    private fun recovery(model: Room3DModel, phase: AiResultPhase): AiResultRecovery = recoveries.findByModelIdAndPhase(requireNotNull(model.id), phase).orElseThrow()

    private fun moveTo(next: LocalDateTime) {
        now = next.toInstant(ZoneOffset.UTC).plusMillis(1)
    }

    private fun analyzed(model: Room3DModel) = AiRoomResponseDto(
        id = model.aiRoomId, status = "waiting_for_correction", aiVertices = vertices(), aiEdges = edges(), viewerUp = listOf(0.0, 1.0, 0.0)
    )

    private fun reconstructed(model: Room3DModel) = AiRoomResponseDto(
        id = model.aiRoomId, status = "completed", finalVertices = vertices(), finalEdges = edges(), viewerUp = listOf(0.0, 1.0, 0.0)
    )

    private fun vertices() = listOf(
        VertexDto("00000000-0000-0000-0000-000000000001", 0.0, 0.0, 0.0, imageIndex = 0),
        VertexDto("00000000-0000-0000-0000-000000000002", 2.0, 1.0, 0.0, imageIndex = 0)
    )

    private fun edges() = listOf(EdgeDto("00000000-0000-0000-0000-000000000003", "00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002"))

    private fun httpFailure(status: Int) = WebClientResponseException.create(status, "Lookup failure", HttpHeaders.EMPTY, byteArrayOf(), StandardCharsets.UTF_8)
}
