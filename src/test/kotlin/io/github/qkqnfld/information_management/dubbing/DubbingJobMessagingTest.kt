package io.github.qkqnfld.information_management.dubbing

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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 더빙 작업 메시지 흐름 통합 테스트 (메시지 큐 실습).
 *
 * 다른 테스트는 메시지 발행을 가짜로 바꾸고 리스너를 꺼 둔다. 이 테스트만 진짜 RabbitMQ를 쓴다.
 * 그래서 "작업 접수 → 메시지 발행 → 리스너 수신 → 작업 처리"가 실제로 이어지는지 확인한다.
 * 브로커가 하는 일(대기 큐에서 작업 큐로 옮기기, 거절한 메시지를 DLQ로 옮기기)도 여기서만 확인할 수 있다.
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
    fun `메시지가 빠진 작업은 점검이 메시지를 다시 보내서 처리된다`() {
        // 작업은 DB에 저장되었는데 메시지는 나가지 못한 상황을 만든다 (저장 직후 서버가 멈춘 경우와 같다)
        val job = dubbingJobRepository.save(
            DubbingJob(memberId = testMembers.newMemberId(), text = "메시지 없이 저장", presetVoice = PresetVoice.SEOHYEON),
        )
        jdbcTemplate.update("update dubbing_jobs set created_at = created_at - interval '2 minutes' where id = ?", job.id)

        worker.republishStuckJobs()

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
         * 리스너도 이 테스트에서만 켠다 (테스트용 properties의 기본값은 꺼짐).
         */
        @JvmStatic
        @DynamicPropertySource
        fun rabbitProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.rabbitmq.host") { rabbit.host }
            registry.add("spring.rabbitmq.port") { rabbit.amqpPort }
            registry.add("spring.rabbitmq.username") { rabbit.adminUsername }
            registry.add("spring.rabbitmq.password") { rabbit.adminPassword }
            registry.add("spring.rabbitmq.listener.simple.auto-startup") { true }
            registry.add("dubbing.queue.retry-delay-ms") { RETRY_DELAY_MS }
        }
    }
}
