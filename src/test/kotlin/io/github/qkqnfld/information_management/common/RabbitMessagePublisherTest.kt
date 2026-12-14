package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.OutgoingMessage
import io.github.qkqnfld.information_management.common.messaging.RabbitMessagePublisher
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.amqp.AmqpConnectException
import org.springframework.amqp.AmqpException
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.ReturnedMessage
import org.springframework.amqp.rabbit.connection.ConnectionFactory
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitOperations
import org.springframework.amqp.rabbit.core.RabbitTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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

    /** 큐 이름별로 가짜 브로커가 할 응답. 여기에 없는 큐에는 ack로 응답한다. */
    private val answers = mutableMapOf<String, BrokerAnswer>()

    @BeforeEach
    fun setUp() {
        whenever(rabbitTemplate.connectionFactory).thenReturn(connectionFactory)
        whenever(connectionFactory.isPublisherConfirms).thenReturn(true)
        whenever(connectionFactory.isPublisherReturns).thenReturn(true)
        whenever(rabbitTemplate.isMandatoryFor(any())).thenReturn(true)

        // invoke: 진짜 RabbitTemplate처럼 넘겨받은 블록을 실행한다
        doAnswer { invocation ->
            invocation.getArgument<RabbitOperations.OperationsCallback<Any?>>(0).doInRabbit(rabbitTemplate)
        }.whenever(rabbitTemplate).invoke<Any?>(any())

        // 발행: 큐 이름에 맞는 응답을 한다
        doAnswer { invocation ->
            val queue = invocation.getArgument<String>(1)
            val correlationData = invocation.getArgument<CorrelationData>(3)
            when (answers[queue] ?: BrokerAnswer.ACK) {
                BrokerAnswer.ACK -> correlationData.future.complete(CorrelationData.Confirm(true, null))
                BrokerAnswer.NACK -> correlationData.future.complete(CorrelationData.Confirm(false, "queue is full"))
                BrokerAnswer.RETURNED -> {
                    // 넣을 큐가 없으면 브로커는 메시지를 돌려보낸 뒤에 ack를 보낸다
                    correlationData.setReturned(ReturnedMessage(Message(ByteArray(0)), 312, "NO_ROUTE", "", queue))
                    correlationData.future.complete(CorrelationData.Confirm(true, null))
                }
                BrokerAnswer.SILENT -> Unit
            }
            null
        }.whenever(rabbitTemplate).convertAndSend(any<String>(), any<String>(), any<Any>(), any<CorrelationData>())
    }

    // ==================== 메시지 하나 ====================

    @Test
    fun `브로커가 ack를 보내면 발행이 정상으로 끝난다`() {
        publisher().publish("some.queue", "본문")

        // 기본 교환기("")로, 큐 이름을 라우팅 키로 보낸다
        verify(rabbitTemplate).convertAndSend(eq(""), eq("some.queue"), eq<Any>("본문"), any<CorrelationData>())
    }

    @Test
    fun `브로커가 nack을 보내면 발행이 예외로 끝난다`() {
        answers["full.queue"] = BrokerAnswer.NACK

        assertFailsWith<AmqpException> {
            publisher().publish("full.queue", "본문")
        }
    }

    @Test
    fun `브로커가 메시지를 돌려보내면 ack가 와도 발행이 예외로 끝난다`() {
        answers["no.such.queue"] = BrokerAnswer.RETURNED

        assertFailsWith<AmqpException> {
            publisher().publish("no.such.queue", "본문")
        }
    }

    @Test
    fun `확인 응답이 시간 안에 오지 않으면 발행이 예외로 끝난다`() {
        answers["slow.queue"] = BrokerAnswer.SILENT

        assertFailsWith<AmqpException> {
            publisher(confirmTimeoutMs = 100).publish("slow.queue", "본문")
        }
    }

    // ==================== 메시지 여러 개 ====================

    @Test
    fun `여러 메시지를 보내면 메시지마다 결과를 돌려주고 한 메시지의 실패가 다른 메시지를 막지 않는다`() {
        answers["full.queue"] = BrokerAnswer.NACK
        answers["no.such.queue"] = BrokerAnswer.RETURNED

        val results = publisher().publishAll(
            listOf(
                OutgoingMessage("some.queue", "1번"),
                OutgoingMessage("full.queue", "2번"),
                OutgoingMessage("no.such.queue", "3번"),
                OutgoingMessage("some.queue", "4번"),
            ),
        )

        // 결과의 순서는 보낸 순서와 같다
        assertEquals(listOf(true, false, false, true), results.map { it.isSuccess })
        // 실패한 메시지 뒤의 메시지도 내보낸다. 내보내는 순서는 받은 순서와 같다.
        inOrder(rabbitTemplate) {
            verify(rabbitTemplate).convertAndSend(eq(""), eq("some.queue"), eq<Any>("1번"), any<CorrelationData>())
            verify(rabbitTemplate).convertAndSend(eq(""), eq("full.queue"), eq<Any>("2번"), any<CorrelationData>())
            verify(rabbitTemplate).convertAndSend(eq(""), eq("no.such.queue"), eq<Any>("3번"), any<CorrelationData>())
            verify(rabbitTemplate).convertAndSend(eq(""), eq("some.queue"), eq<Any>("4번"), any<CorrelationData>())
        }
    }

    @Test
    fun `확인 응답을 기다리는 시간의 한도는 메시지마다가 아니라 묶음 전체에 적용한다`() {
        answers["slow.queue"] = BrokerAnswer.SILENT
        val messages = List(5) { OutgoingMessage("slow.queue", "메시지 $it") }

        val startedAt = System.nanoTime()
        val results = publisher(confirmTimeoutMs = 200).publishAll(messages)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(List(5) { false }, results.map { it.isSuccess })
        // 메시지마다 200ms를 기다리면 1초가 걸린다
        assertTrue(elapsedMs < 600, "묶음 전체에 한도를 한 번만 적용해야 한다: ${elapsedMs}ms")
    }

    @Test
    fun `브로커에 접속할 수 없으면 결과 대신 예외를 낸다`() {
        // 메시지의 문제가 아니다. 부르는 쪽이 이 경우를 메시지의 실패와 구분할 수 있어야 한다.
        doThrow(AmqpConnectException(RuntimeException("Connection refused")))
            .whenever(rabbitTemplate).invoke<Any?>(any())

        assertFailsWith<AmqpConnectException> {
            publisher().publishAll(listOf(OutgoingMessage("some.queue", "본문")))
        }
    }

    @Test
    fun `보낼 메시지가 없으면 브로커를 부르지 않는다`() {
        assertEquals(emptyList(), publisher().publishAll(emptyList()))

        verify(rabbitTemplate, never()).invoke<Any?>(any())
    }

    // ==================== 필수 설정 ====================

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

    /** 가짜 브로커가 발행 하나에 하는 응답. */
    private enum class BrokerAnswer {
        /** 메시지를 큐에 넣었다. */
        ACK,

        /** 메시지를 받지 않았다 (예: 큐가 가득 참). */
        NACK,

        /** 넣을 큐가 없어서 메시지를 돌려보냈다. */
        RETURNED,

        /** 응답하지 않는다. */
        SILENT,
    }
}
