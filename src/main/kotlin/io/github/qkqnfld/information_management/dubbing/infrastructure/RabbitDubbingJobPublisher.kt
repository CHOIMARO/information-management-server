package io.github.qkqnfld.information_management.dubbing.infrastructure

import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.stereotype.Component

/**
 * RabbitMQ로 더빙 작업 id를 보낸다 (메시지 큐 실습).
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

    /**
     * 작업 큐 대신 대기 큐에 넣는다.
     * 얼마나 기다릴지는 메시지가 아니라 대기 큐의 설정(TTL)이 정한다 (DubbingQueueConfig).
     */
    override fun publishDelayed(jobId: Long) {
        rabbitTemplate.convertAndSend(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId.toString())
    }
}
