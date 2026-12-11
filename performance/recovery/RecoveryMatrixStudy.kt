package study

import com.portfolio.backend.BackendApplication
import com.portfolio.backend.domain.model3d.ModelStatus
import com.portfolio.backend.domain.model3d.Room3DModelService
import com.portfolio.backend.domain.model3d.recovery.*
import com.portfolio.backend.domain.room.AiWebhookPhase
import com.portfolio.backend.domain.room.AiWebhookRequest
import com.portfolio.backend.domain.room.RenderStatus
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@SpringBootTest(classes=[BackendApplication::class,PolicyConfig::class], properties=[
    "spring.datasource.url=jdbc:h2:mem:recheck_matrix;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "app.ai.result-recovery.enabled=true","app.ai.result-recovery.worker-enabled=false",
    "outbox.worker.enabled=false","logging.level.root=WARN"
])
@DirtiesContext
class RecoveryMatrixStudy : StudySupport() {
    @field:MockitoBean private lateinit var clock:Clock
    @Autowired lateinit var worker:AiResultRecoveryWorker
    @Autowired lateinit var pipeline:Room3DModelService
    @Volatile private var now=0L
    private data class Case(val group:String, val ready:Long, val offset:Long, val delay:Long)
    private fun cases() = buildList {
        for (off in 0L..4_000L step 1_000L) {
            for (ready in listOf(378L,1_132L,7_700L,11_700L,35_200L,71_200L))
                for (delay in listOf(0L,5_000L,10_000L,-1L))
                    add(Case(if(ready<2000) "demo" else "synthetic",ready,off,delay))
            for (ready in 10_500L..99_500L step 1_000L) add(Case("uniform",ready,off,-1L))
        }
        for (t in listOf(10_000L,15_000L,20_000L,40_000L,45_000L,70_000L))
            for (d in -1L..1L) add(Case("boundary", t+d,0L,-1L))
    }

    @Test fun compare() {
        val epoch=Instant.parse("2026-12-10T00:00:00Z")
        Mockito.`when`(clock.instant()).thenAnswer { epoch.plusMillis(now) }
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
        val room=room()
        val body=mapper.writeValueAsString(mapOf("finalVertices" to vertices,"finalEdges" to edges))
        csv("matrix.csv").use { out ->
            out.appendLine("group,ready_ms,scan_offset_ms,webhook_delay_ms,plan,gets,get_times_ms,visible_ms,lag_ms,source")
            for (case in cases()) {
                for (plan in Plan.entries) {
                    tasks.deleteAllInBatch()
                    models.deleteAllInBatch()
                    policy.plan=plan
                    now=0
                    val job=start(room,case.ready) { now }
                    val callback=if(case.delay<0) Long.MAX_VALUE else case.ready+case.delay
                    var delivered=false
                    var visible:Long?=null
                    var source=""
                    fun record(from:String) {
                        if (visible==null && models.findById(job.id).orElseThrow().status==ModelStatus.WAITING_FOR_MODEL_UPLOAD) {
                            visible=now
                            source=from
                        }
                    }
                    for (tick in case.offset..155_000L step 5_000L) {
                        if(!delivered && callback<=tick) {
                            now=callback
                            pipeline.handleAiWebhook(AiWebhookRequest(job.aiId,RenderStatus.SUCCESS,body,AiWebhookPhase.RECONSTRUCT))
                            delivered=true
                            record("webhook")
                        }
                        now=tick
                        worker.processOnce()
                        record("worker")
                        if(visible!=null && (delivered || case.delay<0)) break
                    }
                    val time=requireNotNull(visible)
                    assertTrue(time>=case.ready && time<=callback)
                    assertTrue(job.gets.all { it<callback && it>=10_000L })
                    if (case.delay<0) assertEquals(time,job.gets.last())
                    if (case.group=="demo" && case.delay in 0L..5000L) assertTrue(job.gets.isEmpty())
                    verify(job)
                    out.appendLine(listOf(case.group,case.ready,case.offset,case.delay,plan,
                        job.gets.size,job.gets.joinToString("|"),time,time-case.ready,source).joinToString(","))
                }
                out.flush()
            }
        }

        // Explore contention separately. Jobs share two claims per five-second scan.
        csv("burst.csv").use { out ->
            out.appendLine("size,pattern,job,ready_ms,plan,gets,get_times_ms,visible_ms,lag_ms")
            for (size in listOf(2, 8, 16)) for (pattern in listOf("early","middle","long","mixed")) {
                for (plan in Plan.entries) {
                    tasks.deleteAllInBatch()
                    models.deleteAllInBatch()
                    now=0
                    policy.plan=plan
                    val jobs=(0 until size).map { i ->
                        val ready=when(pattern) {
                            "early" -> 11_700L
                            "middle" -> 35_200L
                            "long" -> 71_200L
                            else -> listOf(11_700L, 35_200L, 71_200L, 16_000L)[i%4]
                        }
                        start(room,ready) { now }
                    }
                    val observed=mutableMapOf<Long,Long>()
                    for (tick in 0L..250_000L step 5_000L) {
                        now=tick
                        assertTrue(worker.processOnce()<=2)
                        models.findAll().filter { it.status==ModelStatus.WAITING_FOR_MODEL_UPLOAD }
                            .forEach { observed.putIfAbsent(requireNotNull(it.id),tick) }
                        if (observed.size==size) break
                    }
                    jobs.forEachIndexed { i, job ->
                        val visible=observed.getValue(job.id)
                        verify(job)
                        assertEquals(visible,job.gets.last())
                        out.appendLine(listOf(size,pattern,i,job.readyMs,plan,job.gets.size,job.gets.joinToString("|"),
                            visible,visible-job.readyMs).joinToString(","))
                    }
                }
            }
        }
    }
}
