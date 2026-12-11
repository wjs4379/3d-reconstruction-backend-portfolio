package study

import com.portfolio.backend.domain.model3d.*
import com.portfolio.backend.domain.model3d.recovery.*
import com.portfolio.backend.domain.property.Property
import com.portfolio.backend.domain.property.PropertyRepository
import com.portfolio.backend.domain.room.Room
import com.portfolio.backend.domain.room.RoomRepository
import com.portfolio.backend.domain.user.User
import com.portfolio.backend.domain.user.UserRepository
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit.MILLIS
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

enum class Plan { FIXED_30, FIXED_10, EARLY_THEN_30, EXTRA_IN_SLOT, GUARDED }

// Only the interval following a nonterminal GET varies. Scheduling, locks, HTTP,
// validation and persistence all use the application's real implementation.
class StudyPolicy : AiResultRecoveryProperties() {
    @Volatile var plan = Plan.FIXED_30
    init { enabled = true }
    override fun nextPendingCheckAt(task: AiResultRecovery, scheduledAt: LocalDateTime?, now: LocalDateTime): LocalDateTime {
        if (task.phase != AiResultPhase.RECONSTRUCT) return super.nextPendingCheckAt(task, scheduledAt, now)
        val delay: Long = when (plan) {
            Plan.FIXED_30 -> 30_000
            Plan.FIXED_10 -> 10_000
            Plan.EARLY_THEN_30 -> if (task.checkCount == 1) 5_000 else 30_000
            Plan.EXTRA_IN_SLOT -> when (task.checkCount) { 1 -> 5_000; 2 -> 25_000; else -> 30_000 }
            Plan.GUARDED -> return super.nextPendingCheckAt(task, scheduledAt, now)
        }
        return now.plus(delay, MILLIS)
    }
}

@TestConfiguration(proxyBeanMethods = false)
class PolicyConfig {
    @Bean @Primary fun intervalPolicy() = StudyPolicy()
}

abstract class StudySupport {
    @Autowired lateinit var policy: StudyPolicy
    @Autowired lateinit var models: Room3DModelRepository
    @Autowired lateinit var tasks: AiResultRecoveryRepository
    @Autowired lateinit var tracker: AiResultRecoveryTracker
    @Autowired lateinit var properties: PropertyRepository
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var rooms: RoomRepository
    @Autowired lateinit var mapper: JsonMapper

    val vertices = listOf(VertexDto("00000000-0000-0000-0000-000000000001",0.0,0.0,0.0,imageIndex=0),
        VertexDto("00000000-0000-0000-0000-000000000002",2.0,1.0,0.0,imageIndex=0))
    val edges = listOf(EdgeDto("00000000-0000-0000-0000-000000000003", vertices[0].id, vertices[1].id))
    fun room(): Room {
        val property = properties.saveAndFlush(Property(title="Study", address="Test street"))
        val host = users.saveAndFlush(User(email="probe@example.com",name="Study",provider="LOCAL",providerId="study",role="HOST"))
        return rooms.saveAndFlush(Room(property=property,owner=host,roomName="Test room",pricePerNight=1000,maxGuests=1))
    }
    fun csv(name:String) = Files.createDirectories(Path.of("build/reports/recovery")).resolve(name).toFile().bufferedWriter()
    fun start(room:Room, readyMs:Long, elapsed:()->Long): Probe {
        val model = models.saveAndFlush(Room3DModel(room=room,sourceType=ModelSourceType.AI_PIPELINE,status=ModelStatus.RECONSTRUCTING))
        val probe=Probe(requireNotNull(model.id),model.aiRoomId,readyMs,elapsed,
            mapper.writeValueAsBytes(AiRoomResponseDto(id=model.aiRoomId,status="reconstructing")),
            mapper.writeValueAsBytes(AiRoomResponseDto(id=model.aiRoomId,status="completed",finalVertices=vertices,finalEdges=edges)))
        probes[model.aiRoomId]=probe
        tracker.track(model,AiResultPhase.RECONSTRUCT)
        val row=tasks.findByModelIdAndPhase(probe.id,AiResultPhase.RECONSTRUCT).orElseThrow()
        assertEquals(row.createdAt.plusSeconds(10),row.nextCheckAt)
        return probe
    }
    fun verify(probe:Probe) {
        val saved = models.findById(probe.id).orElseThrow()
        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD,saved.status)
        assertNull(saved.modelUrl)
        val data=mapper.readTree(requireNotNull(saved.roomData))
        val reply=mapper.readTree(probe.done)
        assertEquals(reply.required("finalVertices"), data.required("finalVertices"))
        assertEquals(reply.required("finalEdges"), data.required("finalEdges"))
        val row=tasks.findByModelIdAndPhase(probe.id,AiResultPhase.RECONSTRUCT).orElseThrow()
        assertEquals(probe.gets.size,row.checkCount)
        assertEquals(0,row.consecutiveFailures)
        assertEquals(0,unexpected.get())
        probes.remove(probe.aiId)
    }
    class Probe(val id:Long, val aiId:String, val readyMs:Long, val elapsed:()->Long,
                val pending:ByteArray, val done:ByteArray) {
        val gets=CopyOnWriteArrayList<Long>()
    }
    companion object {
        private val probes=ConcurrentHashMap<String,Probe>()
        private val unexpected=AtomicInteger()
        private var server:HttpServer?=null
        @JvmStatic @DynamicPropertySource fun startHttp(registry:DynamicPropertyRegistry) {
            val http = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
            http.createContext("/") { ex ->
                ex.use {
                    val job=probes[it.requestURI.path.removePrefix("/api/v1/rooms/")]
                    if(it.requestMethod!="GET" || job==null) {
                        unexpected.incrementAndGet()
                        it.sendResponseHeaders(404,-1)
                    } else {
                        val at=job.elapsed()
                        job.gets.add(at)
                        val bytes=if(at>=job.readyMs) job.done else job.pending
                        it.responseHeaders.set("Content-Type","application/json")
                        it.sendResponseHeaders(200,bytes.size.toLong())
                        it.responseBody.use { out -> out.write(bytes) }
                    }
                }
            }
            http.start()
            server=http
            registry.add("ai.server.base-url") { "http://127.0.0.1:"+http.address.port }
        }
        @JvmStatic @AfterAll fun closeHttp() { server?.stop(0) }
    }
}
