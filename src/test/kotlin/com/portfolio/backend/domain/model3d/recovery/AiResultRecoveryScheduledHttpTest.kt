package com.portfolio.backend.domain.model3d.recovery

import com.portfolio.backend.domain.model3d.ModelSourceType
import com.portfolio.backend.domain.model3d.ModelStatus
import com.portfolio.backend.domain.model3d.Room3DModel
import com.portfolio.backend.domain.model3d.Room3DModelRepository
import com.portfolio.backend.domain.property.Property
import com.portfolio.backend.domain.property.PropertyRepository
import com.portfolio.backend.domain.room.Room
import com.portfolio.backend.domain.room.RoomRepository
import com.portfolio.backend.domain.user.User
import com.portfolio.backend.domain.user.UserRepository
import com.sun.net.httpserver.HttpServer
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** Actual scheduler -> loopback HTTP GET -> transactionally persisted result, with no frontend call. */
@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:ai_result_recovery_scheduled_http;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "app.ai.result-recovery.enabled=true",
    "app.ai.result-recovery.worker-enabled=true",
    "app.ai.result-recovery.fixed-delay-ms=100",
    "app.ai.result-recovery.grace-period-ms=0",
    "app.ai.result-recovery.poll-interval-ms=1000",
    "app.ai.result-recovery.batch-size=1",
    "outbox.worker.enabled=false"
])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AiResultRecoveryScheduledHttpTest @Autowired constructor(
    private val models: Room3DModelRepository,
    private val rooms: RoomRepository,
    private val properties: PropertyRepository,
    private val users: UserRepository,
    private val recoveries: AiResultRecoveryRepository,
    @param:Qualifier("aiResultRecoveryScheduler") private val recoveryScheduler: ThreadPoolTaskScheduler,
    @param:Qualifier("taskScheduler") private val defaultScheduler: ThreadPoolTaskScheduler
) {
    @Test
    fun `스케줄러가 프론트 요청 없이 AI HTTP 결과를 조회하고 DB에 최종 좌표를 저장한다`() {
        assertNotSame(defaultScheduler, recoveryScheduler)
        assertTrue(recoveryScheduler.threadNamePrefix.startsWith("ai-result-recovery-"))
        assertTrue(defaultScheduler.threadNamePrefix.startsWith("backend-schedule-"))

        val suffix = UUID.randomUUID().toString()
        val aiRoomId = UUID.randomUUID().toString()
        // Register the fake AI's result before the model becomes visible to the background scanner.
        responses[aiRoomId] = completedResult(aiRoomId)
        val property = properties.saveAndFlush(Property(title = "Scheduled recovery $suffix", address = "Seoul"))
        val owner = users.saveAndFlush(User(email = "scheduled-recovery-$suffix@example.com", name = "Scheduled recovery owner", provider = "LOCAL", providerId = suffix, role = "HOST"))
        val room = rooms.saveAndFlush(Room(property = property, owner = owner, roomName = "Scheduled recovery room", pricePerNight = 10000, maxGuests = 2))
        val model = models.saveAndFlush(Room3DModel(room = room, aiRoomId = aiRoomId, sourceType = ModelSourceType.AI_PIPELINE, status = ModelStatus.RECONSTRUCTING))
        val modelId = requireNotNull(model.id)

        // Intentionally do not call processOnce(), tracker.track(), refresh, or any frontend API.
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).untilAsserted {
            val persisted = models.findById(modelId).orElseThrow()
            assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, persisted.status)
            assertNull(persisted.modelUrl, "AI completion must not pretend that a GLB has already been stored")
            assertTrue(persisted.roomData.orEmpty().contains("finalVertices"))
            assertTrue(persisted.roomData.orEmpty().contains("finalEdges"))
            assertEquals(AiResultRecoveryStatus.RESOLVED,
                recoveries.findByModelIdAndPhase(modelId, AiResultPhase.RECONSTRUCT).orElseThrow().status)
            assertTrue(requests.any { it.method == "GET" && it.path == "/api/v1/rooms/$aiRoomId" })
        }

        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.method == "GET" && it.path == "/api/v1/rooms/$aiRoomId" })
        assertEquals(0, requests.count { it.method == "POST" })
        assertEquals(1L, recoveries.count())
    }

    companion object {
        private data class ObservedRequest(val method: String, val path: String)

        private val responses = ConcurrentHashMap<String, ByteArray>()
        private val requests = ConcurrentLinkedQueue<ObservedRequest>()
        private val aiServer: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/rooms") { exchange ->
                val path = exchange.requestURI.path
                requests.add(ObservedRequest(exchange.requestMethod, path))
                val body = responses[path.removePrefix("/api/v1/rooms/")]
                val status = if (exchange.requestMethod != "GET") 405 else if (body == null) 404 else 200
                val bytes = if (status == 200) requireNotNull(body) else "{}".toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun aiOrigin(registry: DynamicPropertyRegistry) {
            registry.add("ai.server.base-url") { "http://127.0.0.1:${aiServer.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stopOwnedAiServer() {
            aiServer.stop(0)
        }

        private fun completedResult(aiRoomId: String): ByteArray = """
            {
              "id": "$aiRoomId",
              "status": "completed",
              "viewerUp": [0.0, 1.0, 0.0],
              "finalVertices": [
                {"id":"00000000-0000-0000-0000-000000000001","x":0.0,"y":0.0,"z":0.0},
                {"id":"00000000-0000-0000-0000-000000000002","x":2.0,"y":1.0,"z":0.0}
              ],
              "finalEdges": [
                {"id":"00000000-0000-0000-0000-000000000003","startVertexId":"00000000-0000-0000-0000-000000000001","endVertexId":"00000000-0000-0000-0000-000000000002"}
              ]
            }
        """.trimIndent().toByteArray()
    }
}
