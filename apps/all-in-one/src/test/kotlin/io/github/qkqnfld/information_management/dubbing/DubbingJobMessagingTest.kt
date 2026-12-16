package io.github.qkqnfld.information_management.dubbing

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.common.messaging.Outbox
import io.github.qkqnfld.information_management.common.messaging.OutboxMessage
import io.github.qkqnfld.information_management.common.messaging.OutboxMessageRepository
import io.github.qkqnfld.information_management.common.messaging.OutboxRelay
import io.github.qkqnfld.information_management.common.messaging.OutgoingMessage
import io.github.qkqnfld.information_management.dubbing.application.DubbingJobWorker
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJob
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJobStatus
import io.github.qkqnfld.information_management.dubbing.domain.PresetVoice
import io.github.qkqnfld.information_management.dubbing.infrastructure.AudioStorage
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsClient
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsErrorType
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsException
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsVoice
import io.github.qkqnfld.information_management.support.TestMembers
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.amqp.AmqpException
import org.springframework.amqp.core.AmqpAdmin
import org.springframework.amqp.core.QueueBuilder
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.rabbitmq.RabbitMQContainer
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 더빙 작업 메시지 흐름 통합 테스트 (메시지 큐 실습).
 *
 * 다른 테스트는 브로커 없이 돈다 (전달자와 리스너를 꺼 둔다). 이 테스트만 진짜 RabbitMQ를 쓴다.
 * 그래서 "작업 접수 → 보낼 편지함 → 전달자 → 브로커 → 리스너 수신 → 작업 처리"가 실제로 이어지는지 확인한다.
 * 브로커가 하는 일(대기 큐에서 작업 큐로 옮기기, 거절한 메시지를 DLQ로 옮기기, 발행 확인 응답, 반환)도 여기서만 확인할 수 있다.
 * TTS 업체(TtsClient)와 S3(AudioStorage)는 여기서도 가짜다.
 *
 * 브로커는 Testcontainers가 컨테이너로 띄운다 (Docker 필요). 로컬의 compose 브로커와는 별개다.
 *
 * 작업을 처리하는 길은 리스너뿐이다.
 * 그래서 이 테스트에서 작업이 COMPLETED가 되면, 메시지를 받아서 처리한 것이다.
 */
@SpringBootTest
@AutoConfigureMockMvc
class DubbingJobMessagingTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var testMembers: TestMembers

    @Autowired
    private lateinit var rabbitTemplate: RabbitTemplate

    @Autowired
    private lateinit var dubbingJobRepository: DubbingJobRepository

    @Autowired
    private lateinit var worker: DubbingJobWorker

    @Autowired
    private lateinit var outbox: Outbox

    @Autowired
    private lateinit var outboxRelay: OutboxRelay

    @Autowired
    private lateinit var outboxMessageRepository: OutboxMessageRepository

    @Autowired
    private lateinit var messagePublisher: MessagePublisher

    @Autowired
    private lateinit var amqpAdmin: AmqpAdmin

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @MockitoBean
    private lateinit var ttsClient: TtsClient

    @MockitoBean
    private lateinit var audioStorage: AudioStorage

    @BeforeEach
    fun setUp() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenReturn(byteArrayOf(1, 2, 3))
    }

    @Test
    fun `더빙을 요청하면 리스너가 메시지를 받아 작업을 처리한다`() {
        val jobId = createJobId("""{"text":"안녕하세요","presetVoice":"SEOHYEON"}""")

        awaitCompleted(jobId)
        verify(ttsClient).synthesize("안녕하세요", TtsVoice.Preset(PresetVoice.SEOHYEON), 1.0)
    }

    @Test
    fun `잘못된 메시지가 와도 리스너는 다음 메시지를 계속 처리한다`() {
        rabbitTemplate.convertAndSend(DubbingQueueConfig.DUBBING_JOB_QUEUE, "작업 id가 아님")
        rabbitTemplate.convertAndSend(DubbingQueueConfig.DUBBING_JOB_QUEUE, "999999")

        val jobId = createJobId("""{"text":"잘못된 메시지 다음","presetVoice":"SEOHYEON"}""")

        awaitCompleted(jobId)
    }

    @Test
    fun `일시적인 오류로 실패한 작업은 대기 큐를 거쳐 다시 처리된다`() {
        whenever(ttsClient.synthesize(any(), any(), any()))
            .thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
            .thenReturn(byteArrayOf(1, 2, 3))

        val jobId = createJobId("""{"text":"한 번 실패","presetVoice":"SEOHYEON"}""")

        // 1번째 시도 실패 → 대기 큐 → (대기 시간) → 작업 큐 → 2번째 시도 성공
        awaitCompleted(jobId)
        verify(ttsClient, times(2)).synthesize(any(), any(), any())
        assertEquals(2, dubbingJobRepository.findByIdOrNull(jobId)?.attempts)
    }

    @Test
    fun `같은 작업의 메시지가 한 번 더 와도 재시도 대기 시간을 지킨다`() {
        // 합성을 시작한 시각을 기록한다. 리스너는 다른 스레드에서 돈다.
        val startedAt = CopyOnWriteArrayList<Long>()
        whenever(ttsClient.synthesize(any(), any(), any())).thenAnswer {
            startedAt += System.nanoTime()
            if (startedAt.size == 1) throw TtsException(TtsErrorType.TEMPORARY, "429")
            byteArrayOf(1, 2, 3)
        }

        val jobId = createJobId("""{"text":"중복과 재시도","presetVoice":"SEOHYEON"}""")
        // 같은 작업의 메시지를 한 번 더 넣는다 (중복). 예: 발행 확인이 시간 초과되어 한 번 더 나간 메시지.
        rabbitTemplate.convertAndSend(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())

        awaitCompleted(jobId)
        // 중복 메시지가 2번째 시도를 바로 시작시키지 못한다. 2번째 시도는 대기 시간이 지난 뒤에 시작한다.
        assertEquals(2, startedAt.size)
        val gapMs = Duration.ofNanos(startedAt[1] - startedAt[0]).toMillis()
        assertTrue(gapMs >= RETRY_DELAY_MS, "대기 시간(${RETRY_DELAY_MS}ms)을 지키지 않았다: ${gapMs}ms")
    }

    @Test
    fun `바로 보내지 못한 메시지는 전달자의 주기 실행이 보내서 처리된다`() {
        // 커밋 직후에 서버가 멈춰서 메시지를 바로 보내지 못한 상황을 만든다.
        // 작업과 메시지를 리포지토리로 직접 저장한다. 이벤트가 없으므로 커밋 직후 전달이 시작되지 않는다.
        val job = dubbingJobRepository.save(
            DubbingJob(memberId = testMembers.newMemberId(), text = "편지함에 남은 메시지", presetVoice = PresetVoice.SEOHYEON),
        )
        val message = outboxMessageRepository.save(
            OutboxMessage(destination = DubbingQueueConfig.DUBBING_JOB_QUEUE, payload = job.id.toString()),
        )

        outboxRelay.relay()

        awaitCompleted(job.id)
        assertNotNull(outboxMessageRepository.findByIdOrNull(message.id)?.publishedAt, "보낸 메시지에 표시가 없다")
    }

    @Test
    fun `메시지가 사라진 작업은 점검이 메시지를 다시 보내서 처리된다`() {
        // 브로커로 나간 메시지가 처리되지 못하고 사라진 상황을 만든다. 작업만 있고 메시지는 어디에도 없다.
        val job = dubbingJobRepository.save(
            DubbingJob(memberId = testMembers.newMemberId(), text = "메시지 없이 남은 작업", presetVoice = PresetVoice.SEOHYEON),
        )
        // 접수한 지 30초가 지난 상황을 만든다 (기준은 20초, 작업의 기한은 2분)
        jdbcTemplate.update("update dubbing_jobs set created_at = created_at - interval '30 seconds' where id = ?", job.id)

        worker.checkStuckJobs()

        awaitCompleted(job.id)
    }

    @Test
    fun `리스너가 거절한 메시지는 DLQ에 쌓인다`() {
        val payload = "DLQ 확인용 메시지"
        rabbitTemplate.convertAndSend(DubbingQueueConfig.DUBBING_JOB_QUEUE, payload)

        // 다른 테스트가 남긴 메시지가 DLQ에 먼저 있을 수 있다. 그래서 이 테스트가 보낸 메시지가 나올 때까지 꺼낸다.
        val found = generateSequence { rabbitTemplate.receiveAndConvert(DubbingQueueConfig.DUBBING_JOB_DEAD_LETTER_QUEUE, RECEIVE_TIMEOUT_MS) }
            .firstOrNull { it == payload }
        assertNotNull(found, "거절한 메시지가 DLQ에 없다")
    }

    // ==================== 발행 확인 ====================
    // 위의 테스트들은 모두 브로커의 ack를 받은 뒤에 진행한다. 여기서는 브로커가 nack을 보내는 경우를 확인한다.

    @Test
    fun `브로커가 메시지를 받지 않으면 발행이 예외로 끝난다`() {
        // 메시지를 1개만 담고, 가득 차면 새 메시지를 받지 않는 큐를 만든다. 브로커는 받지 않은 메시지에 nack을 보낸다.
        // 지속(durable) 큐로 만든다. RabbitMQ 4는 지속하지 않으면서 여러 연결이 함께 쓰는 큐를 받지 않는다.
        val queue = "test.full.${System.nanoTime()}"
        amqpAdmin.declareQueue(
            QueueBuilder.durable(queue).maxLength(1).overflow(QueueBuilder.Overflow.rejectPublish).build(),
        )
        try {
            // 큐에 자리가 있다. 브로커가 ack를 보내고 발행이 정상으로 끝난다.
            messagePublisher.publish(queue, "1번")

            // 큐가 가득 찼다. 브로커가 nack을 보낸다.
            assertFailsWith<AmqpException> {
                messagePublisher.publish(queue, "2번")
            }
        } finally {
            amqpAdmin.deleteQueue(queue)
        }
    }

    // ==================== 반환 ====================
    // 넣을 큐가 없으면 브로커는 메시지를 돌려보내고 ack를 보낸다. 반환을 쓰지 않으면 이 발행은 성공으로 보인다.

    @Test
    fun `넣을 큐가 없으면 발행이 예외로 끝난다`() {
        assertFailsWith<AmqpException> {
            messagePublisher.publish("test.missing.${System.nanoTime()}", "갈 곳 없는 메시지")
        }
    }

    @Test
    fun `넣을 큐가 없는 메시지는 뒤의 메시지를 막지 않고, 큐가 생기면 나간다`() {
        val missingQueue = "test.missing.${System.nanoTime()}"
        val existingQueue = "test.existing.${System.nanoTime()}"
        amqpAdmin.declareQueue(QueueBuilder.durable(existingQueue).build())
        val blocked = outboxMessageRepository.save(OutboxMessage(destination = missingQueue, payload = "큐를 기다리는 메시지"))
        val behind = outboxMessageRepository.save(OutboxMessage(destination = existingQueue, payload = "뒤에 온 메시지"))
        try {
            outboxRelay.relay()

            // 넣을 큐가 없는 메시지는 남는다. 실패를 한 번 기록한다.
            val waiting = assertNotNull(outboxMessageRepository.findByIdOrNull(blocked.id))
            assertNull(waiting.publishedAt, "큐에 들어가지 않은 메시지가 보냄으로 표시되었다")
            assertEquals(1, waiting.attempts)
            // 뒤의 메시지는 같은 전달에서 나간다
            assertNotNull(outboxMessageRepository.findByIdOrNull(behind.id)?.publishedAt, "앞의 메시지가 뒤의 메시지를 막았다")
            assertEquals("뒤에 온 메시지", rabbitTemplate.receiveAndConvert(existingQueue, RECEIVE_TIMEOUT_MS))

            // 큐를 만든다. 다음 시도 시각이 지나면 남은 메시지가 나간다.
            amqpAdmin.declareQueue(QueueBuilder.durable(missingQueue).build())
            outbox.publishPending(now = Instant.now().plus(Duration.ofMinutes(1)))

            assertNotNull(outboxMessageRepository.findByIdOrNull(blocked.id)?.publishedAt, "큐가 생긴 뒤에도 메시지가 나가지 않았다")
            assertEquals("큐를 기다리는 메시지", rabbitTemplate.receiveAndConvert(missingQueue, RECEIVE_TIMEOUT_MS))
        } finally {
            outboxMessageRepository.deleteAllByIdInBatch(listOf(blocked.id, behind.id))
            amqpAdmin.deleteQueue(missingQueue)
            amqpAdmin.deleteQueue(existingQueue)
        }
    }

    // ==================== 여러 메시지를 한 번에 보내기 ====================

    @Test
    fun `여러 메시지를 한 번에 보내면 브로커가 메시지마다 결과를 알려 주고 순서를 지킨다`() {
        val queue = "test.batch.${System.nanoTime()}"
        val fullQueue = "test.batch.full.${System.nanoTime()}"
        val missingQueue = "test.batch.missing.${System.nanoTime()}"
        amqpAdmin.declareQueue(QueueBuilder.durable(queue).build())
        amqpAdmin.declareQueue(QueueBuilder.durable(fullQueue).maxLength(1).overflow(QueueBuilder.Overflow.rejectPublish).build())
        try {
            val results = messagePublisher.publishAll(
                listOf(
                    OutgoingMessage(queue, "1번"),
                    OutgoingMessage(fullQueue, "가득 차기 전"),
                    OutgoingMessage(fullQueue, "가득 찬 뒤"),
                    OutgoingMessage(missingQueue, "갈 곳 없는 메시지"),
                    OutgoingMessage(queue, "2번"),
                    OutgoingMessage(queue, "3번"),
                ),
            )

            // 가득 찬 큐는 nack, 없는 큐는 반환이다. 실패한 메시지 뒤의 메시지도 큐에 들어간다.
            assertEquals(listOf(true, true, false, false, true, true), results.map { it.isSuccess })
            assertEquals(
                listOf("1번", "2번", "3번"),
                List(3) { rabbitTemplate.receiveAndConvert(queue, RECEIVE_TIMEOUT_MS) },
            )
        } finally {
            amqpAdmin.deleteQueue(queue)
            amqpAdmin.deleteQueue(fullQueue)
        }
    }

    @Test
    fun `많은 메시지를 한 번에 보내도 모두 확인을 받고 순서가 바뀌지 않는다`() {
        val queue = "test.batch.many.${System.nanoTime()}"
        amqpAdmin.declareQueue(QueueBuilder.durable(queue).build())
        try {
            val payloads = List(500) { "메시지 $it" }

            val results = messagePublisher.publishAll(payloads.map { OutgoingMessage(queue, it) })

            assertTrue(results.all { it.isSuccess }, "확인을 받지 못한 메시지가 있다")
            assertEquals(payloads, List(500) { rabbitTemplate.receiveAndConvert(queue, RECEIVE_TIMEOUT_MS) })
        } finally {
            amqpAdmin.deleteQueue(queue)
        }
    }

    // ==================== 도우미 ====================

    private fun createJobId(json: String): Long {
        val body = mockMvc.perform(
            post("/dubbing-jobs")
                .header("Authorization", "Bearer ${testMembers.newMemberToken()}")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json),
        ).andExpect(status().isAccepted).andReturn().response.contentAsString
        return Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()
    }

    /** 리스너는 다른 스레드에서 돈다. 그래서 작업이 COMPLETED가 될 때까지 짧게 반복해서 확인한다. */
    private fun awaitCompleted(jobId: Long) {
        await().atMost(AWAIT_TIMEOUT).untilAsserted {
            assertEquals(DubbingJobStatus.COMPLETED, dubbingJobRepository.findByIdOrNull(jobId)?.status)
        }
    }

    companion object {
        private val AWAIT_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** DLQ에서 메시지 하나를 기다리는 최대 시간. */
        private const val RECEIVE_TIMEOUT_MS = 5_000L

        /** 테스트에서 쓰는 재시도 대기 시간. 기본값(10초)은 테스트에 너무 길다. */
        private const val RETRY_DELAY_MS = 300

        /**
         * 테스트용 브로커. 이 클래스가 처음 쓰일 때 컨테이너를 띄운다.
         * 테스트 JVM이 끝나면 Testcontainers가 컨테이너를 지운다.
         */
        private val rabbit = RabbitMQContainer("rabbitmq:4-management").apply { start() }

        /**
         * 컨테이너의 포트는 실행할 때마다 달라진다.
         * 그래서 Spring 컨텍스트를 만들기 전에 접속 설정을 컨테이너의 실제 값으로 바꾼다.
         * 리스너와 커밋 직후 전달도 이 테스트에서만 켠다 (테스트용 properties의 기본값은 꺼짐).
         */
        @JvmStatic
        @DynamicPropertySource
        fun rabbitProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.rabbitmq.host") { rabbit.host }
            registry.add("spring.rabbitmq.port") { rabbit.amqpPort }
            registry.add("spring.rabbitmq.username") { rabbit.adminUsername }
            registry.add("spring.rabbitmq.password") { rabbit.adminPassword }
            registry.add("spring.rabbitmq.listener.simple.auto-startup") { true }
            registry.add("outbox.relay.immediate") { true }
            registry.add("dubbing.queue.retry-delay-ms") { RETRY_DELAY_MS }
        }
    }
}
