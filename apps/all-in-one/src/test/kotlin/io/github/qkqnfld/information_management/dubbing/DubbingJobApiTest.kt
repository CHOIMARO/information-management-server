package io.github.qkqnfld.information_management.dubbing

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.dubbing.application.DubbingJobService
import io.github.qkqnfld.information_management.dubbing.application.DubbingJobWorker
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
import io.micrometer.core.instrument.MeterRegistry
import org.hamcrest.Matchers.endsWith
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.amqp.AmqpRejectAndDontRequeueException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 더빙 작업 API 통합 테스트.
 * TTS 업체(TtsClient), S3(AudioStorage), 브로커 발행(MessagePublisher)만 가짜로 바꾼다.
 * 서비스가 보내는 메시지는 보낼 편지함(outbox_messages)에 저장되었는지로 확인한다.
 * 실제 브로커로 메시지가 가는지는 DubbingJobMessagingTest가 따로 검증한다.
 * Worker의 점검은 자동 실행을 막아 둔다(test application.properties).
 * 테스트는 리스너 메서드(onJobMessage)를 직접 불러 처리 시점을 통제한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
class DubbingJobApiTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var testMembers: TestMembers

    @Autowired
    private lateinit var worker: DubbingJobWorker

    @Autowired
    private lateinit var dubbingJobService: DubbingJobService

    @Autowired
    private lateinit var dubbingJobRepository: DubbingJobRepository

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @MockitoBean
    private lateinit var ttsClient: TtsClient

    @MockitoBean
    private lateinit var audioStorage: AudioStorage

    @MockitoBean
    private lateinit var messagePublisher: MessagePublisher

    private lateinit var token: String

    /**
     * 점검은 회원과 상관없이 오래 멈춘 작업을 모두 찾는다.
     * 이전 테스트가 남긴 작업이 섞이지 않게 테스트마다 작업 테이블을 비운다.
     */
    @BeforeEach
    fun setUp() {
        dubbingJobRepository.deleteAll()
        token = testMembers.newMemberToken()
        whenever(ttsClient.synthesize(any(), any(), any())).thenReturn(byteArrayOf(1, 2, 3))
        whenever(audioStorage.createDownloadUrl(any())).thenReturn("https://s3.test/presigned-url")
    }

    @Test
    fun `AI 목소리로 더빙을 요청하면 202와 PENDING 상태, 상태 조회 주소를 응답한다`() {
        createJob("""{"text":"안녕하세요","presetVoice":"SEOHYEON"}""")
            .andExpect(status().isAccepted)
            .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/dubbing-jobs/")))
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.presetVoice").value("SEOHYEON"))
            .andExpect(jsonPath("$.audioUrl").doesNotExist())
    }

    @Test
    fun `더빙을 요청하면 그 작업의 메시지를 보낼 편지함에 넣는다`() {
        val jobId = createJobId("""{"text":"안녕하세요","presetVoice":"SEOHYEON"}""")

        assertEquals(1, outboxCount(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId))
        // 접수할 때는 브로커를 부르지 않는다. 브로커로 보내는 일은 전달자(OutboxRelay)가 한다.
        verify(messagePublisher, never()).publish(any(), any())
    }

    // ==================== 메시지 수신 ====================
    // 이 테스트 클래스는 브로커 없이 돈다. 그래서 리스너 메서드(onJobMessage)를 직접 부른다.
    // 진짜 브로커에서 메시지가 오는 흐름은 DubbingJobMessagingTest가 검증한다.

    @Test
    fun `메시지를 받으면 그 작업을 처리한다`() {
        val jobId = createJobId("""{"text":"메시지로 시작","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient).synthesize("메시지로 시작", TtsVoice.Preset(PresetVoice.SEOHYEON), 1.0)
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    @Test
    fun `같은 메시지를 두 번 받아도 한 번만 합성한다`() {
        val jobId = createJobId("""{"text":"중복 메시지","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)
        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, times(1)).synthesize(any(), any(), any())
    }

    @Test
    fun `없는 작업의 메시지는 오류 없이 버린다`() {
        worker.onJobMessage("999999", false)

        verify(ttsClient, never()).synthesize(any(), any(), any())
    }

    @Test
    fun `작업 id가 아닌 메시지는 거절한다`() {
        // 거절한 메시지는 브로커가 DLQ로 옮긴다. 그 부분은 DubbingJobMessagingTest가 진짜 브로커로 확인한다.
        assertFailsWith<AmqpRejectAndDontRequeueException> {
            worker.onJobMessage("작업 id가 아님", false)
        }
    }

    // ==================== 재시도 (대기 큐) ====================

    @Test
    fun `일시적인 오류로 실패하면 대기 큐로 갈 메시지를 보낼 편지함에 넣는다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"대기 큐로","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)

        assertEquals(1, outboxCount(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PENDING"))
    }

    @Test
    fun `마지막 시도까지 실패하면 FAILED가 되고 대기 큐로 갈 메시지를 더 넣지 않는다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"세 번 실패","presetVoice":"SEOHYEON"}""")

        repeat(3) {
            worker.onJobMessage(jobId.toString(), false)
            passRetryDelay(jobId)
        }

        // 1번째와 2번째 실패 뒤에만 메시지를 넣는다. 3번째 실패는 FAILED로 끝난다.
        assertEquals(2, outboxCount(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    @Test
    fun `다시 시도해도 소용없는 오류는 대기 큐로 갈 메시지를 넣지 않는다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.INVALID_INPUT, "422"))
        val jobId = createJobId("""{"text":"입력 오류","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)

        assertEquals(0, outboxCount(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    // ==================== 재시도 대기 중에 온 중복 메시지 ====================
    // 다시 시도하려고 기다리는 작업의 상태는 새 작업과 같은 PENDING이다.
    // 그래서 작업에 "다음 시도 시각"을 기록하고, 그 시각 전에 온 메시지로는 작업을 시작하지 않는다.

    @Test
    fun `다음 시도 시각 전에 온 메시지는 작업을 시작하지 않고 대기 큐로 돌려보낸다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"대기 중에 온 중복","presetVoice":"SEOHYEON"}""")
        worker.onJobMessage(jobId.toString(), false)

        // 같은 작업의 메시지가 대기 시간 전에 두 번 더 온다 (중복)
        worker.onJobMessage(jobId.toString(), false)
        worker.onJobMessage(jobId.toString(), false)

        // 시도는 처음 한 번뿐이다. 재시도 횟수를 쓰지 않았다.
        verify(ttsClient, times(1)).synthesize(any(), any(), any())
        assertEquals(1, attemptsOf(jobId))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PENDING"))
        // 실패가 넣은 메시지 1개 + 돌려보낸 메시지 2개
        assertEquals(3, outboxCount(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId))
    }

    @Test
    fun `다음 시도 시각이 지난 뒤에 온 메시지는 작업을 다시 시도한다`() {
        whenever(ttsClient.synthesize(any(), any(), any()))
            .thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
            .thenReturn(byteArrayOf(1, 2, 3))
        val jobId = createJobId("""{"text":"기다린 뒤 재시도","presetVoice":"SEOHYEON"}""")
        worker.onJobMessage(jobId.toString(), false)

        passRetryDelay(jobId)
        worker.onJobMessage(jobId.toString(), false)

        assertEquals(2, attemptsOf(jobId))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    @Test
    fun `브로커가 다시 전달한 메시지도 다음 시도 시각 전에는 작업을 시작하지 않는다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"대기 중에 다시 전달","presetVoice":"SEOHYEON"}""")
        worker.onJobMessage(jobId.toString(), false)

        // 실패를 기록한 뒤 확인 응답을 보내기 전에 서버가 멈추면, 브로커가 같은 메시지를 다시 전달한다
        worker.onJobMessage(jobId.toString(), true)

        verify(ttsClient, times(1)).synthesize(any(), any(), any())
        assertEquals(1, attemptsOf(jobId))
    }

    // ==================== 서버가 처리 도중 멈춘 경우 (다시 전달된 메시지) ====================

    @Test
    fun `처리 중이던 작업의 메시지가 다시 전달되면 그 작업을 이어받는다`() {
        val jobId = createJobId("""{"text":"이어받기","presetVoice":"SEOHYEON"}""")
        // 다른 서버가 작업을 가져간 뒤(PROCESSING) 확인 응답 없이 멈춘 상황을 만든다
        dubbingJobService.claim(jobId, redelivered = false)

        worker.onJobMessage(jobId.toString(), true)

        verify(ttsClient, times(1)).synthesize(any(), any(), any())
        assertEquals(2, dubbingJobRepository.findByIdOrNull(jobId)?.attempts)
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    @Test
    fun `처리 중인 작업의 메시지가 다시 전달된 것이 아니면 버린다`() {
        val jobId = createJobId("""{"text":"다른 서버가 처리 중","presetVoice":"SEOHYEON"}""")
        dubbingJobService.claim(jobId, redelivered = false)

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, never()).synthesize(any(), any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PROCESSING"))
    }

    // ==================== 두 실행이 겹치는 경우 (시도 번호 확인) ====================

    @Test
    fun `늦게 끝난 옛 실행은 이어받은 실행이 완료한 파일을 지우지 않는다`() {
        val jobId = createJobId("""{"text":"두 실행이 겹침","presetVoice":"SEOHYEON"}""")
        // 첫 실행(시도 1)이 합성하는 동안 브로커와의 연결이 끊긴 상황을 만든다.
        // 브로커가 메시지를 다시 전달하고, 그 메시지를 받은 실행(시도 2)이 먼저 끝난다.
        whenever(ttsClient.synthesize(any(), any(), any()))
            .thenAnswer {
                worker.onJobMessage(jobId.toString(), true)
                byteArrayOf(1, 2, 3)
            }
            .thenReturn(byteArrayOf(4, 5, 6))

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, times(2)).synthesize(any(), any(), any())
        // 작업은 이어받은 실행의 결과로 끝났다
        val job = assertNotNull(dubbingJobRepository.findByIdOrNull(jobId))
        assertEquals(DubbingJobStatus.COMPLETED, job.status)
        assertTrue(job.audioKey!!.endsWith("/$jobId-2.mp3"))
        // 옛 실행은 파일을 올린 뒤에 완료를 거절당하고, 자기 파일(시도 1)만 지운다
        val order = inOrder(audioStorage)
        order.verify(audioStorage).upload(argThat { endsWith("/$jobId-1.mp3") }, any(), any())
        order.verify(audioStorage).delete(argThat { endsWith("/$jobId-1.mp3") })
        // 완료된 작업의 파일(시도 2)은 남는다
        verify(audioStorage, never()).delete(argThat { endsWith("/$jobId-2.mp3") })
    }

    @Test
    fun `이어받은 실행이 처리하는 동안 옛 실행의 결과 기록은 거절한다`() {
        val jobId = createJobId("""{"text":"옛 실행의 늦은 기록","presetVoice":"SEOHYEON"}""")
        val first = assertNotNull(dubbingJobService.claim(jobId, redelivered = false))
        // 브로커가 메시지를 다시 전달해서 다른 실행이 작업을 이어받는다
        val second = assertNotNull(dubbingJobService.claim(jobId, redelivered = true))
        assertEquals(1, first.attempt)
        assertEquals(2, second.attempt)

        // 옛 실행이 늦게 실패한다. 이어받은 실행의 작업을 PENDING이나 FAILED로 바꾸지 않는다
        dubbingJobService.recordFailure(jobId, first.attempt, "429", retryable = true)
        dubbingJobService.recordFailure(jobId, first.attempt, "400", retryable = false)
        assertEquals(DubbingJobStatus.PROCESSING, dubbingJobRepository.findByIdOrNull(jobId)?.status)
        assertEquals(0, outboxCount(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId))

        // 옛 실행이 늦게 끝난다. 그 결과로 완료하지 않는다
        assertFalse(dubbingJobService.complete(jobId, first.attempt, "dubbings/test/$jobId-1.mp3"))
        assertEquals(DubbingJobStatus.PROCESSING, dubbingJobRepository.findByIdOrNull(jobId)?.status)

        // 이어받은 실행의 결과는 기록한다
        assertTrue(dubbingJobService.complete(jobId, second.attempt, "dubbings/test/$jobId-2.mp3"))
        val job = assertNotNull(dubbingJobRepository.findByIdOrNull(jobId))
        assertEquals(DubbingJobStatus.COMPLETED, job.status)
        assertEquals("dubbings/test/$jobId-2.mp3", job.audioKey)
    }

    @Test
    fun `완료한 실행은 앞의 시도가 남긴 파일을 지운다`() {
        val jobId = createJobId("""{"text":"앞의 시도가 남긴 파일","presetVoice":"SEOHYEON"}""")
        // 첫 실행(시도 1)이 파일을 올린 뒤에 결과를 기록하지 못하고 멈춘 상황을 만든다
        dubbingJobService.claim(jobId, redelivered = false)

        worker.onJobMessage(jobId.toString(), true)

        verify(audioStorage).upload(argThat { endsWith("/$jobId-2.mp3") }, any(), any())
        // 시도마다 파일 키가 달라서 덮어쓰지 않는다. 그래서 완료한 실행이 앞의 시도의 파일을 지운다
        verify(audioStorage).delete(argThat { endsWith("/$jobId-1.mp3") })
        verify(audioStorage, never()).delete(argThat { endsWith("/$jobId-2.mp3") })
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    @Test
    fun `처리하는 사이에 사용자가 작업을 삭제하면 올린 파일을 지운다`() {
        val jobId = createJobId("""{"text":"처리 중에 삭제","presetVoice":"SEOHYEON"}""")
        // 합성하는 동안 사용자가 작업을 삭제한 상황을 만든다
        whenever(ttsClient.synthesize(any(), any(), any())).thenAnswer {
            mockMvc.perform(delete("/dubbing-jobs/$jobId").authed())
                .andExpect(status().isNoContent)
            byteArrayOf(1, 2, 3)
        }

        worker.onJobMessage(jobId.toString(), false)

        // 완료할 작업이 없다. 이 실행이 올린 파일은 쓰이지 않으므로 지운다
        val order = inOrder(audioStorage)
        order.verify(audioStorage).upload(argThat { endsWith("/$jobId-1.mp3") }, any(), any())
        order.verify(audioStorage).delete(argThat { endsWith("/$jobId-1.mp3") })
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(status().isNotFound)
    }

    // ==================== 점검 (멈춘 작업의 메시지 다시 보내기) ====================
    // 점검은 보낼 편지함을 거치지 않고 브로커로 바로 보낸다. 그래서 MessagePublisher를 불렀는지로 확인한다.
    // 기준: PENDING인 채 20초가 지난 작업의 메시지를 다시 보낸다. 작업의 기한(2분)은 아래 "기한"에서 다룬다.

    @Test
    fun `점검은 방금 접수한 작업의 메시지를 다시 보내지 않는다`() {
        createJobId("""{"text":"방금 접수","presetVoice":"SEOHYEON"}""")

        worker.checkStuckJobs()

        verify(messagePublisher, never()).publish(any(), any())
    }

    @Test
    fun `점검은 오래 멈춘 PENDING 작업의 메시지를 다시 보낸다`() {
        val jobId = createJobId("""{"text":"메시지가 사라진 작업","presetVoice":"SEOHYEON"}""")
        // 접수한 지 30초가 지났는데 아무도 처리하지 않은 상황을 만든다 (기준은 20초)
        passTimeSinceCreated(jobId, "30 seconds")

        worker.checkStuckJobs()

        verify(messagePublisher).publish(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())
        // 기한 안이다. 작업은 그대로 기다린다
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PENDING"))
    }

    @Test
    fun `점검은 다시 시도하려고 기다리는 작업의 메시지를 다시 보내지 않는다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"재시도 대기 중","presetVoice":"SEOHYEON"}""")
        passTimeSinceCreated(jobId, "30 seconds")
        // 방금 한 번 실패했다. 대기 큐로 갈 메시지가 보낼 편지함에 있다.
        worker.onJobMessage(jobId.toString(), false)

        worker.checkStuckJobs()

        verify(messagePublisher, never()).publish(any(), any())
    }

    @Test
    fun `점검은 오래 걸린 시도가 실패한 뒤에 다시 시도하려고 기다리는 작업의 메시지를 다시 보내지 않는다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "503"))
        val jobId = createJobId("""{"text":"오래 걸린 시도 뒤의 재시도 대기","presetVoice":"SEOHYEON"}""")
        passTimeSinceCreated(jobId, "40 seconds")
        worker.onJobMessage(jobId.toString(), false)
        // 방금 실패한 시도가 30초 걸린 상황을 만든다. 시도를 시작한 시각은 PENDING의 기준(20초)보다 오래됐다.
        // 다음 시도 시각은 아직 오지 않았다. 대기 큐로 갈 메시지가 보낼 편지함에 있다.
        jdbcTemplate.update("update dubbing_jobs set started_at = started_at - interval '30 seconds' where id = ?", jobId)

        worker.checkStuckJobs()

        verify(messagePublisher, never()).publish(any(), any())
    }

    @Test
    fun `점검은 다음 시도 시각이 지난 뒤에도 멈춰 있는 작업의 메시지를 다시 보낸다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "503"))
        val jobId = createJobId("""{"text":"대기 큐의 메시지가 사라짐","presetVoice":"SEOHYEON"}""")
        worker.onJobMessage(jobId.toString(), false)
        // 대기 큐의 메시지가 사라진 상황을 만든다. 다음 시도 시각이 30초 전에 지났는데 작업은 PENDING이다.
        jdbcTemplate.update("update dubbing_jobs set next_attempt_at = next_attempt_at - interval '40 seconds' where id = ?", jobId)

        worker.checkStuckJobs()

        verify(messagePublisher).publish(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())
    }

    @Test
    fun `점검은 오래 멈춘 PROCESSING 작업의 메시지를 다시 보내고 받는 쪽이 이어받는다`() {
        // 기한이 PROCESSING의 기준(5분)보다 긴 설정에서만 생기는 경우다.
        // 기본값에서는 기한이 2분이라서 5분 동안 멈춘 작업은 이미 기한을 넘었다 (아래 "기한"의 테스트).
        // 그래서 처리를 시작한 시각만 과거로 옮겨서 "기한 안인데 오래 멈춘" 상황을 만든다.
        val jobId = createJobId("""{"text":"처리 도중 멈춤","presetVoice":"SEOHYEON"}""")
        dubbingJobService.claim(jobId, redelivered = false)
        jdbcTemplate.update("update dubbing_jobs set started_at = started_at - interval '6 minutes' where id = ?", jobId)

        worker.checkStuckJobs()
        verify(messagePublisher).publish(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())

        // 점검이 보낸 메시지는 다시 전달된 메시지가 아니다. 그래도 오래 멈춘 작업이므로 이어받는다.
        worker.onJobMessage(jobId.toString(), false)
        assertEquals(2, dubbingJobRepository.findByIdOrNull(jobId)?.attempts)
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    // ==================== 기한 (접수한 뒤 2분이 지나면 새 시도를 시작하지 않는다) ====================

    @Test
    fun `기한이 지난 작업의 메시지를 받으면 합성하지 않고 FAILED로 끝낸다`() {
        val jobId = createJobId("""{"text":"큐에서 오래 기다린 작업","presetVoice":"SEOHYEON"}""")
        // 작업 프로그램이 내려가 있는 동안 메시지가 큐에서 3분을 기다린 상황을 만든다 (기한은 2분)
        passTimeSinceCreated(jobId, "3 minutes")

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, never()).synthesize(any(), any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
        assertEquals("기한이 지났습니다", failureReasonOf(jobId))
    }

    @Test
    fun `점검은 기한이 지난 PENDING 작업을 FAILED로 끝내고 메시지를 다시 보내지 않는다`() {
        val jobId = createJobId("""{"text":"메시지가 사라진 채 기한을 넘긴 작업","presetVoice":"SEOHYEON"}""")
        passTimeSinceCreated(jobId, "3 minutes")

        worker.checkStuckJobs()

        verify(messagePublisher, never()).publish(any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    @Test
    fun `FAILED로 끝난 작업은 그 뒤에 메시지가 와도 다시 시작하지 않는다`() {
        val jobId = createJobId("""{"text":"끝난 작업","presetVoice":"SEOHYEON"}""")
        passTimeSinceCreated(jobId, "3 minutes")
        worker.checkStuckJobs()

        // 큐에 남아 있던 메시지가 뒤늦게 온 상황이다
        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, never()).synthesize(any(), any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    @Test
    fun `점검은 기한이 지나도 방금 처리를 시작한 작업은 끝내지 않는다`() {
        val jobId = createJobId("""{"text":"기한 직전에 시작한 작업","presetVoice":"SEOHYEON"}""")
        dubbingJobService.claim(jobId, redelivered = false)
        // 시도는 진행 중인데 접수한 지는 3분이 지난 상황을 만든다
        passTimeSinceCreated(jobId, "3 minutes")

        worker.checkStuckJobs()

        verify(messagePublisher, never()).publish(any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PROCESSING"))
        // 시작한 시도는 끝까지 한다
        assertTrue(dubbingJobService.complete(jobId, attempt = 1, audioKey = "dubbings/test/$jobId-1.mp3"))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    @Test
    fun `점검은 기한이 지났고 처리 도중 멈춘 작업을 FAILED로 끝낸다`() {
        val jobId = createJobId("""{"text":"처리 도중 멈춘 채 기한을 넘긴 작업","presetVoice":"SEOHYEON"}""")
        dubbingJobService.claim(jobId, redelivered = false)
        // 7분 전에 접수했고 6분 전에 처리를 시작한 뒤로 소식이 없는 상황을 만든다 (PROCESSING의 기준은 5분)
        passTimeSinceCreated(jobId, "7 minutes")
        jdbcTemplate.update("update dubbing_jobs set started_at = started_at - interval '6 minutes' where id = ?", jobId)

        worker.checkStuckJobs()

        verify(messagePublisher, never()).publish(any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    @Test
    fun `일시적인 오류가 나도 다음 시도가 기한 뒤이면 기다리지 않고 FAILED로 끝낸다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"기한이 얼마 남지 않은 작업","presetVoice":"SEOHYEON"}""")
        // 기한(120초)까지 8초가 남았다. 다시 시도하려면 10초를 기다려야 한다
        passTimeSinceCreated(jobId, "112 seconds")

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, times(1)).synthesize(any(), any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
        assertEquals(0, outboxCount(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId))
        assertEquals("기한이 지났습니다 (마지막 오류: 429)", failureReasonOf(jobId))
    }

    @Test
    fun `FAILED로 끝난 작업을 끝난 이유마다 지표로 센다`() {
        val deadlineBefore = failedCount(DubbingJobService.REASON_DEADLINE)
        val errorBefore = failedCount(DubbingJobService.REASON_ERROR)

        // 기한을 넘긴 작업 둘: 하나는 메시지를 받은 쪽이 끝내고, 하나는 점검이 끝낸다
        val byMessage = createJobId("""{"text":"기한 초과 1","presetVoice":"SEOHYEON"}""")
        passTimeSinceCreated(byMessage, "3 minutes")
        worker.onJobMessage(byMessage.toString(), false)
        val byCheck = createJobId("""{"text":"기한 초과 2","presetVoice":"SEOHYEON"}""")
        passTimeSinceCreated(byCheck, "3 minutes")
        worker.checkStuckJobs()
        // 업체가 거절한 작업 하나
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.INVALID_INPUT, "422"))
        val rejected = createJobId("""{"text":"입력 오류","presetVoice":"SEOHYEON"}""")
        worker.onJobMessage(rejected.toString(), false)

        assertEquals(deadlineBefore + 2, failedCount(DubbingJobService.REASON_DEADLINE))
        assertEquals(errorBefore + 1, failedCount(DubbingJobService.REASON_ERROR))
    }

    // ==================== 처리 결과 ====================

    @Test
    fun `Worker가 처리하면 COMPLETED가 되고 다운로드 URL이 생긴다`() {
        val jobId = createJobId("""{"text":"안녕하세요","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient).synthesize("안녕하세요", TtsVoice.Preset(PresetVoice.SEOHYEON), 1.0)
        // 파일 키에는 시도 번호가 들어간다 (첫 시도는 1)
        verify(audioStorage).upload(argThat { startsWith("dubbings/") && endsWith("/$jobId-1.mp3") }, any(), eq("audio/mpeg"))
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("COMPLETED"))
            .andExpect(jsonPath("$.audioUrl").value("https://s3.test/presigned-url"))
            .andExpect(jsonPath("$.completedAt").isNotEmpty)
    }

    @Test
    fun `내 목소리로 요청하면 업체 목소리 id로 합성한다`() {
        val voiceId = registerVoice("uc_my_voice")
        val jobId = createJobId("""{"text":"내 목소리 테스트","customVoiceId":$voiceId}""")

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient).synthesize("내 목소리 테스트", TtsVoice.Custom("uc_my_voice"), 1.0)
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
            .andExpect(jsonPath("$.customVoiceId").value(voiceId))
    }

    @Test
    fun `남의 목소리로는 더빙할 수 없고 404를 응답한다`() {
        val othersVoiceId = registerVoice("uc_others", withToken = testMembers.newMemberToken())

        createJob("""{"text":"훔친 목소리","customVoiceId":$othersVoiceId}""")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.code").value("CUSTOM_VOICE_NOT_FOUND"))
    }

    @Test
    fun `목소리를 둘 다 지정하거나 하나도 지정하지 않으면 400을 응답한다`() {
        createJob("""{"text":"둘 다","presetVoice":"SEOHYEON","customVoiceId":1}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.fieldErrors[0].field").value("voiceSelectedOnce"))

        createJob("""{"text":"하나도 없음"}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.fieldErrors[0].field").value("voiceSelectedOnce"))
    }

    @Test
    fun `속도를 보내면 그 배율로 합성하고 응답에 담는다`() {
        val jobId = createJobId("""{"text":"빠르게","presetVoice":"JINWOO","speed":1.35}""")

        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient).synthesize("빠르게", TtsVoice.Preset(PresetVoice.JINWOO), 1.35)
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.speed").value(1.35))
    }

    @Test
    fun `속도를 보내지 않으면 보통 속도(1_0)다`() {
        createJob("""{"text":"보통","presetVoice":"SEOHYEON"}""")
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.speed").value(1.0))
    }

    @Test
    fun `속도가 0_5~2_0 범위를 벗어나면 400을 응답한다`() {
        createJob("""{"text":"너무 느림","presetVoice":"SEOHYEON","speed":0.4}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.fieldErrors[0].field").value("speed"))

        createJob("""{"text":"너무 빠름","presetVoice":"SEOHYEON","speed":2.1}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.fieldErrors[0].field").value("speed"))
    }

    @Test
    fun `텍스트가 비었거나 200자를 넘으면 400을 응답한다`() {
        createJob("""{"text":"  ","presetVoice":"SEOHYEON"}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.fieldErrors[0].field").value("text"))

        createJob("""{"text":"${"가".repeat(201)}","presetVoice":"SEOHYEON"}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.fieldErrors[0].field").value("text"))
    }

    @Test
    fun `일시적인 오류는 다시 시도하고 3번 실패하면 FAILED가 된다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.TEMPORARY, "429"))
        val jobId = createJobId("""{"text":"재시도","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PENDING"))

        passRetryDelay(jobId)
        worker.onJobMessage(jobId.toString(), false)
        passRetryDelay(jobId)
        worker.onJobMessage(jobId.toString(), false)

        verify(ttsClient, times(3)).synthesize(any(), any(), any())
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
            .andExpect(jsonPath("$.audioUrl").doesNotExist())
    }

    @Test
    fun `입력 오류는 다시 시도하지 않고 바로 FAILED가 된다`() {
        whenever(ttsClient.synthesize(any(), any(), any())).thenThrow(TtsException(TtsErrorType.INVALID_INPUT, "422"))
        val jobId = createJobId("""{"text":"입력 오류","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)

        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
    }

    @Test
    fun `S3 업로드가 실패하면 다시 시도한다`() {
        whenever(audioStorage.upload(any(), any(), any())).thenThrow(RuntimeException("S3 down"))
        val jobId = createJobId("""{"text":"업로드 실패","presetVoice":"SEOHYEON"}""")

        worker.onJobMessage(jobId.toString(), false)

        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("PENDING"))
    }

    @Test
    fun `처리 전에 내 목소리를 삭제하면 그 작업은 FAILED가 된다`() {
        val voiceId = registerVoice("uc_to_delete")
        val jobId = createJobId("""{"text":"삭제될 목소리","customVoiceId":$voiceId}""")
        mockMvc.perform(delete("/voices/$voiceId").authed()).andExpect(status().isNoContent)

        worker.onJobMessage(jobId.toString(), false)

        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("FAILED"))
            .andExpect(jsonPath("$.customVoiceId").doesNotExist())
    }

    @Test
    fun `남의 작업은 조회할 수 없고 404를 응답한다`() {
        val othersJobId = createJobId("""{"text":"남의 작업","presetVoice":"SEOHYEON"}""", withToken = testMembers.newMemberToken())

        mockMvc.perform(get("/dubbing-jobs/$othersJobId").authed())
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.code").value("DUBBING_JOB_NOT_FOUND"))
    }

    @Test
    fun `목록에는 내 작업만 최신순으로 보인다`() {
        createJobId("""{"text":"첫 번째","presetVoice":"SEOHYEON"}""")
        createJobId("""{"text":"두 번째","presetVoice":"SEOHYEON"}""")
        createJobId("""{"text":"남의 작업","presetVoice":"SEOHYEON"}""", withToken = testMembers.newMemberToken())

        mockMvc.perform(get("/dubbing-jobs").authed())
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.totalElements").value(2))
            .andExpect(jsonPath("$.content[0].text").value("두 번째"))
            .andExpect(jsonPath("$.content[1].text").value("첫 번째"))
    }

    @Test
    fun `작업을 삭제하면 S3 파일도 지우고 다시 조회하면 404다`() {
        val jobId = createJobId("""{"text":"삭제 테스트","presetVoice":"SEOHYEON"}""")
        worker.onJobMessage(jobId.toString(), false)

        mockMvc.perform(delete("/dubbing-jobs/$jobId").authed())
            .andExpect(status().isNoContent)

        verify(audioStorage).delete(argThat { endsWith("/$jobId-1.mp3") })
        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(status().isNotFound)
    }

    // ==================== 도우미 ====================

    private fun createJob(json: String, withToken: String = token): ResultActions {
        return mockMvc.perform(
            post("/dubbing-jobs")
                .authed(withToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json),
        )
    }

    private fun createJobId(json: String, withToken: String = token): Long {
        val body = createJob(json, withToken).andExpect(status().isAccepted).andReturn().response.contentAsString
        return Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()
    }

    /**
     * 재시도 대기 시간이 지난 상황을 만든다. 다음 시도 시각을 과거로 옮긴다.
     * 진짜 흐름에서는 대기 큐가 그 시간만큼 메시지를 붙잡았다가 전달한다.
     */
    private fun passRetryDelay(jobId: Long) {
        jdbcTemplate.update("update dubbing_jobs set next_attempt_at = next_attempt_at - interval '1 minute' where id = ?", jobId)
    }

    /**
     * 접수한 뒤로 시간이 지난 상황을 만든다. 접수 시각을 과거로 옮긴다.
     * @param interval PostgreSQL의 기간 표기. 예: "30 seconds", "3 minutes"
     */
    private fun passTimeSinceCreated(jobId: Long, interval: String) {
        jdbcTemplate.update("update dubbing_jobs set created_at = created_at - cast(? as interval) where id = ?", interval, jobId)
    }

    private fun failureReasonOf(jobId: Long): String? {
        return jdbcTemplate.queryForObject("select failure_reason from dubbing_jobs where id = ?", String::class.java, jobId)
    }

    /** FAILED로 끝난 작업의 수를 세는 지표의 지금 값. reason은 끝난 이유다. */
    private fun failedCount(reason: String): Double {
        return meterRegistry.counter(DubbingJobService.FAILED_METRIC, "reason", reason).count()
    }

    private fun attemptsOf(jobId: Long): Int {
        return jdbcTemplate.queryForObject("select attempts from dubbing_jobs where id = ?", Int::class.java, jobId)!!
    }

    /** 보낼 편지함에서 이 작업의 메시지 수를 센다. destination은 메시지가 갈 큐의 이름이다. */
    private fun outboxCount(destination: String, jobId: Long): Int {
        return jdbcTemplate.queryForObject(
            "select count(*) from outbox_messages where destination = ? and payload = ?",
            Int::class.java, destination, jobId.toString(),
        )!!
    }

    /** 업체가 providerVoiceId를 발급한다고 가정하고 내 목소리를 등록한 뒤, 우리 쪽 목소리 id를 반환한다. */
    private fun registerVoice(providerVoiceId: String, withToken: String = token): Long {
        whenever(ttsClient.cloneVoice(any(), any(), any(), anyOrNull())).thenReturn(providerVoiceId)
        val body = mockMvc.perform(
            multipart("/voices")
                .file(MockMultipartFile("file", "sample.wav", "audio/wav", byteArrayOf(1, 2, 3)))
                .param("name", "내 목소리")
                .param("consentAgreed", "true")
                .authed(withToken),
        ).andExpect(status().isCreated).andReturn().response.contentAsString
        return Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()
    }


    /**
     * 요청에 인증 토큰을 싣는다. Spring 7에서는 일반 요청 빌더와 multipart 요청 빌더의
     * 공통 부모가 AbstractMockHttpServletRequestBuilder라서, 그 타입에 확장 함수를 건다.
     */
    private fun <B : AbstractMockHttpServletRequestBuilder<B>> B.authed(withToken: String = token): B {
        return this.header("Authorization", "Bearer $withToken")
    }
}
