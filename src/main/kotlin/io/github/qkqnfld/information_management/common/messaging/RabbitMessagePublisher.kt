package io.github.qkqnfld.information_management.common.messaging

import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.stereotype.Component

/**
 * RabbitMQ로 메시지를 보낸다 (메시지 큐 실습).
 * RabbitTemplate은 Spring Boot가 application.properties의 spring.rabbitmq 설정으로 만들어 준다.
 */
@Component
class RabbitMessagePublisher(
    private val rabbitTemplate: RabbitTemplate,
) : MessagePublisher {

    /**
     * RabbitMQ에서 보내는 쪽은 큐가 아니라 교환기(exchange)로 메시지를 보낸다.
     * 교환기를 지정하지 않으면 기본 교환기가 받는다.
     * 기본 교환기는 라우팅 키와 이름이 같은 큐에 메시지를 넣는다. 그래서 라우팅 키로 큐 이름을 준다.
     *
     * 이 메서드가 정상으로 끝나도, 브로커가 메시지를 저장했다는 보장은 아니다.
     * 브로커의 확인을 받으려면 발행 확인(publisher confirms)을 켜야 한다. 지금은 켜지 않았다.
     */
    override fun publish(destination: String, payload: String) {
        rabbitTemplate.convertAndSend(destination, payload)
    }
}
