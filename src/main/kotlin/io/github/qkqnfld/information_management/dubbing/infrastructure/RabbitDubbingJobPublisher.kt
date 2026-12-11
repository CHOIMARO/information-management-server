package io.github.qkqnfld.information_management.dubbing.infrastructure

import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.stereotype.Component

/**
 * RabbitMQ로 더빙 작업 id를 보낸다 (메시지 큐 실습 1단계).
 * RabbitTemplate은 Spring Boot가 application.properties의 spring.rabbitmq 설정으로 만들어 준다.
 */
@Component
class RabbitDubbingJobPublisher(
    private val rabbitTemplate: RabbitTemplate,
) : DubbingJobPublisher {

    /**
     * RabbitMQ에서 보내는 쪽은 큐가 아니라 교환기(exchange)로 메시지를 보낸다.
     * 교환기를 지정하지 않으면 기본 교환기가 받는다.
     * 기본 교환기는 라우팅 키와 이름이 같은 큐에 메시지를 넣는다. 그래서 라우팅 키로 큐 이름을 준다.
     *
     * 본문은 작업 id를 문자열로 보낸다. 관리 화면에서 내용을 바로 읽을 수 있다.
     */
    override fun publish(jobId: Long) {
        rabbitTemplate.convertAndSend(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())
    }
}
