package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.AiRoomResponseDto
import com.portfolio.backend.domain.model3d.ModelSourceType
import com.portfolio.backend.domain.model3d.Room3DModel
import com.portfolio.backend.domain.model3d.Room3DModelRepository
import com.portfolio.backend.domain.property.Property
import com.portfolio.backend.domain.property.PropertyRepository
import com.portfolio.backend.domain.room.Room
import com.portfolio.backend.domain.room.RoomRepository
import com.portfolio.backend.domain.user.User
import com.portfolio.backend.domain.user.UserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:ai_recovery_grace;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "app.ai.result-recovery.enabled=true",
    "app.ai.result-recovery.worker-enabled=false"
])
class AiResultRecoveryGraceTest @Autowired constructor(
    private val recoveries: AiResultRecoveryRepository,
    private val tracker: AiResultRecoveryTracker,
    private val service: AiResultRecoveryService,
    private val models: Room3DModelRepository,
    private val rooms: RoomRepository,
    private val properties: PropertyRepository,
    private val users: UserRepository
) {
    @field:MockitoBean private lateinit var clock: Clock

    private val start = Instant.parse("2026-12-11T00:00:00Z")
    private var now = start
    private lateinit var room: Room

    @BeforeEach
    fun reset() {
        recoveries.deleteAllInBatch()
        models.deleteAllInBatch()
        rooms.deleteAllInBatch()
        properties.deleteAllInBatch()
        users.deleteAllInBatch()
        Mockito.`when`(clock.instant()).thenAnswer { now }
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
        val owner = users.save(User(email = "grace@example.com", name = "Grace", provider = "LOCAL", providerId = "grace", role = "HOST"))
        val property = properties.save(Property(title = "Test property", address = "Seoul"))
        room = rooms.save(Room(property = property, owner = owner, roomName = "Room", pricePerNight = 10000, maxGuests = 2))
    }

    @Test
    fun `함께 시작한 분석과 재구성의 첫 조회 시각은 각각 60초와 10초다`() {
        for (phase in AiResultPhase.entries) {
            val model = models.save(Room3DModel(room = room, sourceType = ModelSourceType.AI_PIPELINE, status = phase.expectedStatus()))
            tracker.track(model, phase)
        }

        now = start.plusMillis(9_999)
        assertEquals(emptyList<ClaimedAiResultRecovery>(), service.claimBatch())
        now = start.plusSeconds(10)
        assertEquals(listOf(AiResultPhase.RECONSTRUCT), service.claimBatch().map { it.phase })
        now = start.plusMillis(59_999)
        assertEquals(emptyList<ClaimedAiResultRecovery>(), service.claimBatch())
        now = start.plusSeconds(60)
        assertEquals(listOf(AiResultPhase.ANALYZE), service.claimBatch().map { it.phase })
    }

    @Test
    fun `비어 있는 설정은 단계별 기본값을 쓰고 재구성 재정의가 기존 공통 설정보다 우선한다`() {
        fun boundDelays(shared: String, reconstruction: String): Pair<Long, Long> {
            val settings = MapConfigurationPropertySource(mapOf(
                "app.ai.result-recovery.grace-period-ms" to shared,
                "app.ai.result-recovery.reconstruction-grace-period-ms" to reconstruction
            ))
            val policy = Binder(settings).bindOrCreate("app.ai.result-recovery", AiResultRecoveryProperties::class.java)
            return policy.firstCheckDelayMs(AiResultPhase.ANALYZE) to policy.firstCheckDelayMs(AiResultPhase.RECONSTRUCT)
        }

        assertEquals(60_000L to 10_000L, boundDelays("", ""))
        assertEquals(20_000L to 20_000L, boundDelays("20000", ""))
        assertEquals(60_000L to 8_000L, boundDelays("", "8000"))
        assertEquals(20_000L to 0L, boundDelays("20000", "0"))
    }

    private fun track(phase: AiResultPhase = AiResultPhase.RECONSTRUCT): Room3DModel {
        val model = models.save(Room3DModel(room = room, sourceType = ModelSourceType.AI_PIPELINE, status = phase.expectedStatus()))
        tracker.track(model, phase)
        return model
    }

    private fun expectNext(at: Long, next: Long) {
        now = start.plusSeconds(at)
        val claim = service.claimBatch().single()
        val status = if (claim.phase == AiResultPhase.ANALYZE) "analyzing" else "reconstructing"
        check(service.applyResult(claim, AiRoomResponseDto(id = claim.aiRoomId, status = status)))
        val row = recoveries.findById(claim.id).orElseThrow()
        assertEquals(LocalDateTime.ofInstant(start.plusSeconds(next), ZoneOffset.UTC), row.nextCheckAt)
        assertEquals(0, row.consecutiveFailures)
    }

    @Test
    fun `재구성은 5초 뒤 한 번만 더 보고 처음 정한 40초와 70초 조회를 유지한다`() {
        val model = track()
        expectNext(10, 15)
        tracker.track(model, AiResultPhase.RECONSTRUCT)
        now = start.plusMillis(14_999)
        assertEquals(emptyList<ClaimedAiResultRecovery>(), service.claimBatch())
        expectNext(15, 40)
        expectNext(40, 70)
        expectNext(70, 100)
    }

    @Test
    fun `첫 조회가 한 주기 밀렸으면 조기 조회를 추가하지 않는다`() {
        track()
        expectNext(15, 45)
        expectNext(45, 75)
    }

    @Test
    fun `조기 조회가 밀리면 정규 일정을 따르되 한 스캔 간격은 확보한다`() {
        track()
        expectNext(10, 15)
        expectNext(39, 44)
    }

    @Test
    fun `분석 처리 중에는 30초 간격을 유지한다`() {
        track(AiResultPhase.ANALYZE)
        expectNext(60, 90)
        expectNext(90, 120)
    }

    @Test
    fun `첫 HTTP 오류의 백오프로 15초에 재조회해도 정상 주기는 30초다`() {
        track()
        now = start.plusSeconds(10)
        check(service.markFailure(service.claimBatch().single(), IllegalStateException("offline")))
        expectNext(15, 45)
    }

    @Test
    fun `조회 거절 후 16초에 수동 재개한 경우 조기 조회로 해석하지 않는다`() {
        val model = track()
        now = start.plusSeconds(10)
        val denied = org.springframework.web.reactive.function.client.WebClientResponseException.create(
            403, "Forbidden", org.springframework.http.HttpHeaders.EMPTY, byteArrayOf(), null)
        check(service.markFailure(service.claimBatch().single(), denied))
        now = start.plusSeconds(16)
        tracker.resume(model)
        expectNext(16, 46)
    }

    @Test
    fun `조기 조회를 끄거나 간격이 너무 짧으면 기존 설정을 지킨다`() {
        val t = LocalDateTime.ofInstant(start, ZoneOffset.UTC)
        val task = AiResultRecovery(modelId = 1, phase = AiResultPhase.RECONSTRUCT, checkCount = 1,
            createdAt = t, updatedAt = t, nextCheckAt = t.plusSeconds(10), deadlineAt = t.plusHours(1))
        val policy = AiResultRecoveryProperties()
        policy.reconstructionRecheckMs = 0
        assertEquals(t.plusSeconds(40), policy.nextPendingCheckAt(task, t, t.plusSeconds(10)))
        policy.reconstructionRecheckMs = 5_000
        policy.pollIntervalMs = 8_000
        assertEquals(t.plusSeconds(18), policy.nextPendingCheckAt(task, t, t.plusSeconds(10)))
        policy.pollIntervalMs = 30_000
        assertEquals(t.plusSeconds(40), policy.nextPendingCheckAt(task, null, t.plusSeconds(10)))
    }
}
