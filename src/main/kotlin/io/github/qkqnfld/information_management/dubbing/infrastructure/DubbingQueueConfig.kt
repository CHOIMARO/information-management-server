package io.github.qkqnfld.information_management.dubbing.infrastructure

import org.springframework.amqp.core.Queue
import org.springframework.amqp.core.QueueBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 더빙 작업 큐를 선언한다 (메시지 큐 실습 1단계).
 *
 * Queue를 Bean으로 등록하면, 서버가 브로커에 처음 접속할 때 Spring이 그 큐를 브로커에 만든다.
 * 같은 이름과 같은 설정의 큐가 이미 있으면 그대로 둔다. 그래서 서버를 여러 번 띄워도 안전하다.
 */
@Configuration
class DubbingQueueConfig {

    /**
     * durable 큐는 브로커를 다시 시작해도 남는다.
     * 큐 안의 메시지까지 남으려면 메시지도 persistent여야 한다. RabbitTemplate의 기본값이 persistent다.
     */
    @Bean
    fun dubbingJobQueue(): Queue = QueueBuilder.durable(DUBBING_JOB_QUEUE).build()

    companion object {
        /** 더빙 작업 id가 쌓이는 큐의 이름. 보내는 쪽과 받는 쪽이 같은 이름을 쓴다. */
        const val DUBBING_JOB_QUEUE = "dubbing.jobs"
    }
}
