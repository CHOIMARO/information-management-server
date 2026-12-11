package io.github.qkqnfld.information_management.common.messaging

import org.springframework.amqp.AmqpException
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * RabbitMQ로 메시지를 보낸다 (메시지 큐 실습).
 * RabbitTemplate은 Spring Boot가 application.properties의 spring.rabbitmq 설정으로 만들어 준다.
 *
 * 발행 확인(publisher confirms)을 쓴다 (메시지 큐 실습 6단계).
 * RabbitMQ의 발행은 기본적으로 "보내고 끝"이다. 브로커가 메시지를 받았는지 보내는 쪽은 알 수 없다.
 * 발행 확인을 켜면 브로커가 메시지마다 응답을 보낸다.
 * - ack: 브로커가 메시지를 책임진다. 지속 큐에 가는 메시지는 디스크에 쓴 뒤에 보낸다.
 * - nack: 브로커가 메시지를 받지 못했다 (예: 큐가 가득 참, 브로커 내부 오류).
 * 이 클래스는 ack를 받은 뒤에만 발행을 성공으로 본다.
 */
@Component
class RabbitMessagePublisher(
    private val rabbitTemplate: RabbitTemplate,
    @Value("\${messaging.confirm-timeout-ms:5000}") private val confirmTimeoutMs: Long,
) : MessagePublisher {

    init {
        // 발행 확인이 꺼져 있으면 브로커가 응답을 보내지 않는다. 그러면 모든 발행이 시간 초과로 실패한다.
        // 원인을 찾기 어려운 장애가 되므로, 설정이 빠졌으면 서버를 시작하지 않는다.
        check(rabbitTemplate.connectionFactory.isPublisherConfirms) {
            "발행 확인이 꺼져 있습니다. spring.rabbitmq.publisher-confirm-type=correlated 설정이 필요합니다."
        }
    }

    /**
     * 메시지를 보내고 브로커의 확인 응답을 기다린다. ack가 아니면 예외를 낸다.
     *
     * RabbitMQ에서 보내는 쪽은 큐가 아니라 교환기(exchange)로 메시지를 보낸다.
     * 기본 교환기(이름이 빈 문자열)는 라우팅 키와 이름이 같은 큐에 메시지를 넣는다. 그래서 라우팅 키로 큐 이름을 준다.
     *
     * CorrelationData: 이 발행의 확인 응답을 받는 창구다. 응답은 다른 스레드로 나중에 온다.
     * future가 그 응답을 전달한다. 여기서는 응답이 올 때까지 기다린다.
     *
     * 예외를 내는 경우:
     * - 브로커에 접속할 수 없다 (convertAndSend가 예외를 낸다).
     * - 브로커가 nack을 보냈다.
     * - 확인 응답이 시간 안에 오지 않았다. 브로커가 메시지를 받았는지는 알 수 없다.
     *   부르는 쪽이 다시 보내면 같은 메시지가 두 번 갈 수 있다 (최소 한 번).
     *
     * 아직 잡지 못하는 경우: 큐가 없으면 브로커는 메시지를 버리고 ack를 보낸다.
     * 이 경우를 잡으려면 mandatory 표시와 반환(returns)을 켜야 한다. 지금은 켜지 않았다.
     */
    override fun publish(destination: String, payload: String) {
        val correlationData = CorrelationData()
        rabbitTemplate.convertAndSend(DEFAULT_EXCHANGE, destination, payload, correlationData)
        val confirm = try {
            correlationData.future.get(confirmTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw AmqpException("브로커의 확인 응답이 ${confirmTimeoutMs}ms 안에 오지 않음: destination=$destination", e)
        } catch (e: InterruptedException) {
            // 서버를 끄는 중이다. 중단 표시를 되살리고 발행 실패로 처리한다.
            Thread.currentThread().interrupt()
            throw AmqpException("확인 응답을 기다리다가 중단됨: destination=$destination", e)
        }
        if (!confirm.ack()) {
            throw AmqpException("브로커가 메시지를 받지 않음(nack): destination=$destination, reason=${confirm.reason()}")
        }
    }

    companion object {
        /** 기본 교환기의 이름. 라우팅 키와 이름이 같은 큐로 메시지를 보낸다. */
        private const val DEFAULT_EXCHANGE = ""
    }
}
