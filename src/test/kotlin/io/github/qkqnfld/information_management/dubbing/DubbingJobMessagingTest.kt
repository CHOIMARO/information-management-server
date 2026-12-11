package io.github.qkqnfld.information_management.dubbing

import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.support.TestMembers
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.rabbitmq.RabbitMQContainer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 더빙 작업 메시지 발행 통합 테스트 (메시지 큐 실습 1단계).
 *
 * 다른 테스트는 DubbingJobPublisher를 가짜로 바꾼다. 이 테스트만 진짜 RabbitMQ를 쓴다.
 * 그래서 "Spring이 브로커에 접속해 큐를 만들고 메시지를 넣는다"까지 확인한다.
 *
 * 브로커는 Testcontainers가 컨테이너로 띄운다 (Docker 필요). 로컬의 compose 브로커와는 별개다.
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

    @Test
    fun `더빙을 요청하면 작업 id가 큐에 메시지로 들어간다`() {
        val token = testMembers.newMemberToken()

        val body = mockMvc.perform(
            post("/dubbing-jobs")
                .header("Authorization", "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"text":"안녕하세요","presetVoice":"SEOHYEON"}"""),
        ).andExpect(status().isAccepted).andReturn().response.contentAsString
        val jobId = Regex("\"id\":(\\d+)").find(body)!!.groupValues[1]

        // 큐에서 메시지 하나를 꺼낸다. 메시지가 올 때까지 최대 5초 기다린다.
        val message = rabbitTemplate.receiveAndConvert(DubbingQueueConfig.DUBBING_JOB_QUEUE, RECEIVE_TIMEOUT_MS)

        assertEquals(jobId, message)
    }

    companion object {
        private const val RECEIVE_TIMEOUT_MS = 5_000L

        /**
         * 테스트용 브로커. 이 클래스가 처음 쓰일 때 컨테이너를 띄운다.
         * 테스트 JVM이 끝나면 Testcontainers가 컨테이너를 지운다.
         */
        private val rabbit = RabbitMQContainer("rabbitmq:4-management").apply { start() }

        /**
         * 컨테이너의 포트는 실행할 때마다 달라진다.
         * 그래서 Spring 컨텍스트를 만들기 전에 접속 설정을 컨테이너의 실제 값으로 바꾼다.
         */
        @JvmStatic
        @DynamicPropertySource
        fun rabbitProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.rabbitmq.host") { rabbit.host }
            registry.add("spring.rabbitmq.port") { rabbit.amqpPort }
            registry.add("spring.rabbitmq.username") { rabbit.adminUsername }
            registry.add("spring.rabbitmq.password") { rabbit.adminPassword }
        }
    }
}
