package io.github.qkqnfld.information_management.dubbing.infrastructure

/**
 * 더빙 작업이 접수되었음을 메시지 큐에 알리는 계약. Service는 이 인터페이스에만 의존한다.
 * 브로커를 바꿀 때는 구현체만 교체한다 (현재 구현: RabbitDubbingJobPublisher).
 * 테스트에서는 @MockitoBean으로 가짜 구현을 끼운다.
 */
interface DubbingJobPublisher {

    /**
     * 작업 id를 큐에 넣는다.
     * 메시지에는 id만 담는다. 작업의 내용과 상태는 DB(dubbing_jobs)가 가진다.
     */
    fun publish(jobId: Long)
}
