package study

import com.portfolio.backend.BackendApplication
import com.portfolio.backend.domain.model3d.ModelStatus
import com.portfolio.backend.domain.model3d.recovery.AiResultPhase
import com.portfolio.backend.domain.model3d.recovery.AiResultRecoveryStatus
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.annotation.DirtiesContext
import java.util.concurrent.Delayed
import java.util.concurrent.TimeUnit

@SpringBootTest(classes=[BackendApplication::class,PolicyConfig::class], properties=[
    "spring.datasource.url=jdbc:h2:mem:recheck_wall;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "app.ai.result-recovery.enabled=true","app.ai.result-recovery.worker-enabled=true",
    "outbox.worker.enabled=false"
])
@DirtiesContext
class RecoveryWallStudy : StudySupport() {
    @Autowired @field:Qualifier("aiResultRecoveryScheduler")
    lateinit var scheduler:ThreadPoolTaskScheduler

    // Align registration just before a real scan. The scan, HTTP and DB use wall time.
    private fun align() {
        val limit=System.nanoTime()+12_000_000_000L
        while (System.nanoTime()<limit) {
            val next=scheduler.scheduledThreadPoolExecutor.queue.peek() as? Delayed
            if (next?.getDelay(TimeUnit.MILLISECONDS) in 650L..730L) return
            Thread.sleep(15)
        }
        error("no scheduled scan")
    }

    @Test fun compare() {
        val room=room()
        csv("wall.csv").use { out ->
            out.appendLine("plan,ready_ms,gets,get_times_ms,upload_wait_observed_ms,lag_ms")
            // The selected policy goes first so that it also pays the HTTP client startup cost.
            for (plan in Plan.entries.reversed()) {
                policy.plan=plan
                align()
                val origin=System.nanoTime()
                fun elapsed()=(System.nanoTime()-origin)/1_000_000
                val jobs=listOf(11_700L,35_200L).map { start(room,it,::elapsed) }
                val observed=mutableMapOf<Long,Long>()
                while (observed.size!=jobs.size && elapsed()<70_000) {
                    for (job in jobs) if (job.id !in observed &&
                        models.findById(job.id).orElseThrow().status==ModelStatus.WAITING_FOR_MODEL_UPLOAD)
                        observed[job.id]=elapsed()
                    Thread.sleep(40)
                }
                for (job in jobs) {
                    val visible=observed.getValue(job.id)
                    verify(job)
                    assertEquals(AiResultRecoveryStatus.RESOLVED,
                        tasks.findByModelIdAndPhase(job.id,AiResultPhase.RECONSTRUCT).orElseThrow().status)
                    assertTrue(job.gets.first()>=10_000 && job.gets.last()>=job.readyMs)
                    assertTrue(job.gets.dropLast(1).all { it<job.readyMs })
                    out.appendLine(listOf(plan,job.readyMs,job.gets.size,job.gets.joinToString("|"),visible,visible-job.readyMs).joinToString(","))
                }
                out.flush()
            }
        }
    }
}
