package io.github.qkqnfld.information_management.dubbing.infrastructure

import org.springframework.amqp.core.Queue
import org.springframework.amqp.core.QueueBuilder
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 더빙 작업에 쓰는 큐 세 개를 선언한다 (메시지 큐 실습).
 *
 * Queue를 Bean으로 등록하면, 서버가 브로커에 처음 접속할 때 Spring이 그 큐를 브로커에 만든다.
 * 같은 이름과 같은 설정의 큐가 이미 있으면 그대로 둔다. 그래서 서버를 여러 번 띄워도 안전하다.
 *
 * 메시지가 움직이는 길 (3단계):
 * ```
 * 접수 ──▶ [dubbing.jobs] ──▶ 리스너
 *             ▲     │
 *             │     └─ 리스너가 거절한 메시지 ──▶ [dubbing.jobs.dlq]  사람이 확인할 때까지 쌓인다
 *             │
 *             └─ 대기 시간이 끝난 메시지 ── [dubbing.jobs.wait] ◀── 다시 시도할 작업의 id
 * ```
 *
 * 화살표 두 개(거절한 메시지, 대기 시간이 끝난 메시지)는 브로커가 옮긴다. 앱 코드가 옮기지 않는다.
 * 이 기능의 이름이 dead letter(죽은 메시지)다. 큐에서 메시지가 "죽으면" 브로커가 정해 둔 곳으로 다시 보낸다.
 * 메시지가 죽는 경우: 소비자가 거절했다 (다시 넣지 않음), 수명(TTL)이 끝났다, 큐가 가득 찼다.
 *
 * 주의: 이미 있는 큐의 설정(인자)은 바꿀 수 없다.
 * 설정이 다른 큐를 같은 이름으로 선언하면 브로커가 PRECONDITION_FAILED로 거절한다.
 * 큐의 설정을 바꿨다면 브로커에서 기존 큐를 먼저 지운다 (관리 화면의 Queues and Streams > 큐 선택 > Delete Queue).
 */
@Configuration
class DubbingQueueConfig(
    @Value("\${dubbing.queue.retry-delay-ms:10000}") private val retryDelayMs: Int,
) {

    /**
     * 작업 큐. 리스너가 이 큐에서 작업 id를 받는다.
     *
     * durable 큐는 브로커를 다시 시작해도 남는다.
     * 큐 안의 메시지까지 남으려면 메시지도 persistent여야 한다. RabbitTemplate의 기본값이 persistent다.
     *
     * deadLetter 설정: 이 큐에서 죽은 메시지(리스너가 거절한 메시지)를 DLQ로 보낸다.
     * 보낼 곳은 "교환기 + 라우팅 키"로 적는다. 기본 교환기는 라우팅 키와 이름이 같은 큐에 메시지를 넣는다.
     */
    @Bean
    fun dubbingJobQueue(): Queue = QueueBuilder.durable(DUBBING_JOB_QUEUE)
        .deadLetterExchange(DEFAULT_EXCHANGE)
        .deadLetterRoutingKey(DUBBING_JOB_DEAD_LETTER_QUEUE)
        .build()

    /**
     * 대기 큐. 다시 시도할 작업의 id가 여기서 정해진 시간만큼 기다린다.
     *
     * 이 큐를 읽는 소비자는 없다. 그래서 메시지는 수명(TTL)이 끝날 때까지 큐에 남는다.
     * 수명이 끝난 메시지도 죽은 메시지다. 브로커가 그 메시지를 작업 큐로 보낸다.
     * 결과는 "정해진 시간 뒤에 다시 전달"이다. RabbitMQ의 기본 기능만으로 지연 전달을 만드는 흔한 방법이다.
     */
    @Bean
    fun dubbingJobWaitQueue(): Queue = QueueBuilder.durable(DUBBING_JOB_WAIT_QUEUE)
        .ttl(retryDelayMs)
        .deadLetterExchange(DEFAULT_EXCHANGE)
        .deadLetterRoutingKey(DUBBING_JOB_QUEUE)
        .build()

    /**
     * 죽은 메시지 큐(dead letter queue, DLQ). 리스너가 처리할 수 없어서 거절한 메시지가 쌓인다.
     * 이 큐를 읽는 소비자는 없다. 사람이 관리 화면에서 메시지를 확인하고, 원인을 고친 뒤에 지우거나 다시 보낸다.
     */
    @Bean
    fun dubbingJobDeadLetterQueue(): Queue = QueueBuilder.durable(DUBBING_JOB_DEAD_LETTER_QUEUE).build()

    companion object {
        /** 더빙 작업 id가 쌓이는 큐의 이름. 보내는 쪽과 받는 쪽이 같은 이름을 쓴다. */
        const val DUBBING_JOB_QUEUE = "dubbing.jobs"

        /** 다시 시도할 작업의 id가 기다리는 큐의 이름. */
        const val DUBBING_JOB_WAIT_QUEUE = "dubbing.jobs.wait"

        /** 처리할 수 없는 메시지가 쌓이는 큐의 이름. */
        const val DUBBING_JOB_DEAD_LETTER_QUEUE = "dubbing.jobs.dlq"

        /** 기본 교환기의 이름은 빈 문자열이다. */
        private const val DEFAULT_EXCHANGE = ""
    }
}
