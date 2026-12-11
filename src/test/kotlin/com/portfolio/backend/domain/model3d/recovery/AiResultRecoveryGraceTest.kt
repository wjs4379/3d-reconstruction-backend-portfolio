package com.portfolio.backend.domain.model3d.recovery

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
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:ai_recovery_grace;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "app.ai.result-recovery.enabled=true",
    "app.ai.result-recovery.worker-enabled=false"
])
class AiResultRecoveryGraceTest @Autowired constructor(
    private val tracker: AiResultRecoveryTracker,
    private val service: AiResultRecoveryService,
    private val models: Room3DModelRepository,
    private val rooms: RoomRepository,
    private val properties: PropertyRepository,
    private val users: UserRepository
) {
    @field:MockitoBean private lateinit var clock: Clock

    @Test
    fun `함께 시작한 분석과 재구성의 첫 조회 시각은 각각 60초와 10초다`() {
        val start = Instant.parse("2026-12-11T00:00:00Z")
        var now = start
        Mockito.`when`(clock.instant()).thenAnswer { now }
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
        val owner = users.save(User(email = "grace@example.com", name = "Grace", provider = "LOCAL", providerId = "grace", role = "HOST"))
        val property = properties.save(Property(title = "Test property", address = "Seoul"))
        val room = rooms.save(Room(property = property, owner = owner, roomName = "Room", pricePerNight = 10000, maxGuests = 2))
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
}
