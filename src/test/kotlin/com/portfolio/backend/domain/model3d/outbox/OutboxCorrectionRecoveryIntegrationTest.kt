package com.portfolio.backend.domain.model3d.outbox

import com.portfolio.backend.domain.model3d.*
import com.portfolio.backend.domain.property.Property
import com.portfolio.backend.domain.property.PropertyRepository
import com.portfolio.backend.domain.room.AiWebhookPhase
import com.portfolio.backend.domain.room.AiWebhookRequest
import com.portfolio.backend.domain.room.RenderStatus
import com.portfolio.backend.domain.room.Room
import com.portfolio.backend.domain.room.RoomRepository
import com.portfolio.backend.domain.user.User
import com.portfolio.backend.domain.user.UserRepository
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDateTime
import java.util.UUID

/** Real database transactions and persisted leases; the remote AI acknowledgement is controlled. */
@SpringBootTest
class OutboxCorrectionRecoveryIntegrationTest @Autowired constructor(
    private val users: UserRepository, private val properties: PropertyRepository, private val rooms: RoomRepository,
    private val models: Room3DModelRepository, private val pipeline: Room3DModelService,
    private val dispatch: OutboxDispatchService, private val json: JsonMapper
) {
    @field:MockitoBean private lateinit var ai: AiServerClient
    @field:MockitoSpyBean private lateinit var outbox: OutboxEventRepository
    private val correction = CorrectionRequestDto(listOf(VertexDto("aaaaaaaa-0000-0000-0000-000000000001",10.0,20.0,0.0,imageIndex=0)),emptyList())

    @Test fun `correction transition commits with a persisted immutable command before any HTTP delivery`() {
        val model=fixture()
        pipeline.applyCorrectionAndReconstruct(requireNotNull(model.room.id),correction,requireNotNull(model.id))
        val command=command(model)
        assertEquals(ModelStatus.RECONSTRUCTING,models.findById(requireNotNull(model.id)).orElseThrow().status)
        assertEquals(OutboxStatus.PENDING,command.status)
        assertEquals(OutboxEventType.AI_CORRECTION_RECONSTRUCT,command.eventType)
        val payload=json.readValue(command.payload,AiCorrectionReconstructRequestDto::class.java)
        assertEquals(model.aiRoomId,payload.aiRoomId);assertEquals(correction,payload.correction)
        Mockito.verifyNoInteractions(ai)
    }
    @Test fun `outbox insert failure rolls back the reconstructing model transition`() {
        val model=fixture()
        Mockito.doThrow(IllegalStateException("forced command insert failure")).`when`(outbox).save(Mockito.any(OutboxEvent::class.java))
        assertThrows(IllegalStateException::class.java) {
            pipeline.applyCorrectionAndReconstruct(requireNotNull(model.room.id),correction,requireNotNull(model.id))
        }
        assertEquals(ModelStatus.WAITING_FOR_CORRECTION,models.findById(requireNotNull(model.id)).orElseThrow().status)
        Mockito.verifyNoInteractions(ai)
    }
    @Test fun `lost database acknowledgement is replayed after lease expiry using the same correction and idempotency key`() {
        val model=fixture();pipeline.applyCorrectionAndReconstruct(requireNotNull(model.room.id),correction,requireNotNull(model.id))
        val persisted=command(model);val id=requireNotNull(persisted.id)
        val original=dispatch.claimBatch(100).first { it.id==id }
        Mockito.`when`(ai.sendCorrection(model.aiRoomId,correction,"${original.idempotencyKey}:correction")).thenReturn(Mono.empty())
        Mockito.`when`(ai.reconstruct(model.aiRoomId,"${original.idempotencyKey}:reconstruct")).thenReturn(Mono.empty())
        dispatch.send(original).block()
        Mockito.doThrow(IllegalStateException("simulated lost database ACK")).`when`(outbox).markSentIfOwned(
            Mockito.eq(original.id),Mockito.eq(original.lockToken) ?: "",Mockito.eq(OutboxStatus.PROCESSING) ?: OutboxStatus.PROCESSING,Mockito.eq(OutboxStatus.SENT) ?: OutboxStatus.SENT,Mockito.any(LocalDateTime::class.java) ?: LocalDateTime.now()
        )
        assertThrows(IllegalStateException::class.java) { dispatch.markSent(original) }
        val abandoned=outbox.findById(id).orElseThrow()
        assertEquals(OutboxStatus.PROCESSING,abandoned.status)
        abandoned.lockedUntil=LocalDateTime.now().minusSeconds(1);outbox.saveAndFlush(abandoned)
        val recovered=dispatch.claimBatch(100).first { it.id==id }
        assertNotEquals(original.lockToken,recovered.lockToken)
        assertEquals(original.idempotencyKey,recovered.idempotencyKey)
        assertEquals(original.payload,recovered.payload)
        assertEquals(OutboxEventType.AI_CORRECTION_RECONSTRUCT,recovered.eventType)
        assertEquals(2,recovered.attemptCount)
        dispatch.send(recovered).block()
        // Remove the controlled acknowledgement failure; the replacement owner can now commit SENT.
        Mockito.reset(outbox)
        assertTrue(dispatch.markSent(recovered))
        assertEquals(OutboxStatus.SENT,outbox.findById(id).orElseThrow().status)
        Mockito.verify(ai,Mockito.times(2)).sendCorrection(model.aiRoomId,correction,"${original.idempotencyKey}:correction")
        Mockito.verify(ai,Mockito.times(2)).reconstruct(model.aiRoomId,"${original.idempotencyKey}:reconstruct")
    }
    @Test
    fun `a committed result before reclaim settles the expired delivery without another send`() {
        val model = fixture()
        pipeline.applyCorrectionAndReconstruct(requireNotNull(model.room.id), correction, requireNotNull(model.id))
        val first = dispatch.claimBatch(100).single { it.aggregateId == model.aiRoomId }
        val points = listOf(
            VertexDto(UUID.randomUUID().toString(), 0.0, 0.0, 0.0),
            VertexDto(UUID.randomUUID().toString(), 1.0, 1.0, 0.0)
        )
        val edges = listOf(EdgeDto(UUID.randomUUID().toString(), points[0].id, points[1].id))
        val result = json.writeValueAsString(mapOf("finalVertices" to points, "finalEdges" to edges))
        pipeline.handleAiWebhook(AiWebhookRequest(model.aiRoomId, RenderStatus.SUCCESS, result, AiWebhookPhase.RECONSTRUCT))

        val abandoned = command(model)
        abandoned.lockedUntil = LocalDateTime.now().minusSeconds(1)
        outbox.saveAndFlush(abandoned)
        assertTrue(dispatch.claimBatch(100).none { it.id == first.id })
        val settled = command(model)
        assertEquals(OutboxStatus.SENT, settled.status)
        assertEquals(1, settled.attemptCount)
        assertNotNull(settled.sentAt)
        assertNull(settled.lockToken)
        assertNull(settled.lockedUntil)
        assertFalse(dispatch.markSent(first))
        assertEquals(ModelStatus.WAITING_FOR_MODEL_UPLOAD, models.findById(requireNotNull(model.id)).orElseThrow().status)
    }

    @Test
    fun `reconstruction in progress confirms only the analysis of the same room`() {
        val model = fixture()
        pipeline.applyCorrectionAndReconstruct(requireNotNull(model.room.id), correction, requireNotNull(model.id))
        val retry = command(model)
        retry.attemptCount = 1
        outbox.saveAndFlush(retry)
        val now = LocalDateTime.now()
        val analysis = outbox.saveAndFlush(OutboxEvent(
            aggregateId = model.aiRoomId, eventType = OutboxEventType.AI_ANALYZE, payload = "{}",
            attemptCount = 1, lastError = "timeout", nextAttemptAt = now.minusSeconds(1), createdAt = now, updatedAt = now
        ))

        val claimed = dispatch.claimBatch(100).filter { it.aggregateId == model.aiRoomId }
        assertEquals(listOf(retry.id), claimed.map { it.id })
        assertEquals(2, claimed.single().attemptCount)
        val settled = outbox.findById(requireNotNull(analysis.id)).orElseThrow()
        assertEquals(OutboxStatus.SENT, settled.status)
        assertNull(settled.lastError)
        assertEquals(1, settled.attemptCount)
    }

    private fun command(model:Room3DModel)=outbox.findAll().single { it.aggregateId==model.aiRoomId && it.eventType==OutboxEventType.AI_CORRECTION_RECONSTRUCT }
    private fun fixture():Room3DModel {
        val suffix=UUID.randomUUID().toString()
        val owner=users.saveAndFlush(User(email="durable-$suffix@example.com",name="Owner",provider="TEST",providerId=suffix,role="HOST"))
        val property=properties.saveAndFlush(Property(title="Durable building",address="Seoul",creatorUserId=owner.id))
        val room=rooms.saveAndFlush(Room(property=property,owner=owner,roomName="Durable room",pricePerNight=1000,maxGuests=1))
        return models.saveAndFlush(Room3DModel(room=room,status=ModelStatus.WAITING_FOR_CORRECTION))
    }
}
