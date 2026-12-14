package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.RabbitMessagePublisher
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.amqp.AmqpException
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.ReturnedMessage
import org.springframework.amqp.rabbit.connection.ConnectionFactory
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitTemplate
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * RabbitMessagePublisher의 발행 확인과 반환 처리 단위 테스트.
 *
 * Spring 컨텍스트와 브로커 없이 돈다. RabbitTemplate을 가짜로 바꾸고, 브로커의 확인 응답을 직접 흉내 낸다.
 * 그래서 진짜 브로커로는 만들기 어려운 경우(응답이 오지 않음)도 확인할 수 있다.
 * 진짜 브로커가 보내는 ack, nack, 반환은 DubbingJobMessagingTest가 확인한다.
 */
class RabbitMessagePublisherTest {

    private val rabbitTemplate: RabbitTemplate = mock()
    private val connectionFactory: ConnectionFactory = mock()

    @BeforeEach
    fun setUp() {
        whenever(rabbitTemplate.connectionFactory).thenReturn(connectionFactory)
        whenever(connectionFactory.isPublisherConfirms).thenReturn(true)
        whenever(connectionFactory.isPublisherReturns).thenReturn(true)
        whenever(rabbitTemplate.isMandatoryFor(any())).thenReturn(true)
    }

    @Test
    fun `브로커가 ack를 보내면 발행이 정상으로 끝난다`() {
        brokerAnswers(CorrelationData.Confirm(true, null))

        publisher().publish("some.queue", "본문")

        // 기본 교환기("")로, 큐 이름을 라우팅 키로 보낸다
        verify(rabbitTemplate).convertAndSend(eq(""), eq("some.queue"), eq<Any>("본문"), any<CorrelationData>())
    }

    @Test
    fun `브로커가 nack을 보내면 발행이 예외로 끝난다`() {
        brokerAnswers(CorrelationData.Confirm(false, "queue is full"))

        assertFailsWith<AmqpException> {
            publisher().publish("some.queue", "본문")
        }
    }

    @Test
    fun `브로커가 메시지를 돌려보내면 ack가 와도 발행이 예외로 끝난다`() {
        // 넣을 큐가 없으면 브로커는 메시지를 돌려보낸 뒤에 ack를 보낸다.
        val returned = ReturnedMessage(Message("본문".toByteArray()), 312, "NO_ROUTE", "", "no.such.queue")
        brokerAnswers(CorrelationData.Confirm(true, null), returned)

        assertFailsWith<AmqpException> {
            publisher().publish("no.such.queue", "본문")
        }
    }

    @Test
    fun `확인 응답이 시간 안에 오지 않으면 발행이 예외로 끝난다`() {
        // 가짜 RabbitTemplate은 아무 응답도 만들지 않는다. 브로커가 응답하지 않는 상황과 같다.
        assertFailsWith<AmqpException> {
            publisher(confirmTimeoutMs = 100).publish("some.queue", "본문")
        }
    }

    @Test
    fun `발행 확인 설정이 꺼져 있으면 만들 수 없다`() {
        whenever(connectionFactory.isPublisherConfirms).thenReturn(false)

        // 서버가 시작할 때 이 예외로 멈춘다. 설정이 빠진 것을 바로 알 수 있다.
        assertFailsWith<IllegalStateException> {
            publisher()
        }
    }

    @Test
    fun `반환 설정이 꺼져 있으면 만들 수 없다`() {
        whenever(connectionFactory.isPublisherReturns).thenReturn(false)

        assertFailsWith<IllegalStateException> {
            publisher()
        }
    }

    @Test
    fun `메시지에 mandatory 표시가 붙지 않으면 만들 수 없다`() {
        // 연결이 돌아온 메시지를 받을 준비를 해도, 표시가 없으면 브로커는 메시지를 돌려보내지 않는다.
        whenever(rabbitTemplate.isMandatoryFor(any())).thenReturn(false)

        assertFailsWith<IllegalStateException> {
            publisher()
        }
    }

    // ==================== 도우미 ====================

    private fun publisher(confirmTimeoutMs: Long = 1_000) = RabbitMessagePublisher(rabbitTemplate, confirmTimeoutMs)

    /**
     * 메시지를 보내면 브로커가 이 확인 응답을 돌려주는 것처럼 꾸민다.
     * returned를 주면 브로커가 메시지를 먼저 돌려보낸 것처럼 꾸민다.
     */
    private fun brokerAnswers(confirm: CorrelationData.Confirm, returned: ReturnedMessage? = null) {
        doAnswer { invocation ->
            val correlationData = invocation.getArgument<CorrelationData>(3)
            returned?.let { correlationData.setReturned(it) }
            correlationData.future.complete(confirm)
            null
        }.whenever(rabbitTemplate).convertAndSend(any<String>(), any<String>(), any<Any>(), any<CorrelationData>())
    }
}
