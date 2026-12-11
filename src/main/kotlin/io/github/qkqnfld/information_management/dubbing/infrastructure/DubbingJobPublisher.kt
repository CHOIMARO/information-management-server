package io.github.qkqnfld.information_management.dubbing.infrastructure

/**
 * 처리할 더빙 작업이 있음을 메시지 큐에 알리는 계약. Service는 이 인터페이스에만 의존한다.
 * 브로커를 바꿀 때는 구현체만 교체한다 (현재 구현: RabbitDubbingJobPublisher).
 * 테스트에서는 @MockitoBean으로 가짜 구현을 끼운다.
 */
interface DubbingJobPublisher {

    /**
     * 작업 id를 큐에 넣는다.
     * 메시지에는 id만 담는다. 작업의 내용과 상태는 DB(dubbing_jobs)가 가진다.
     */
    fun publish(jobId: Long)

    /**
     * 작업 id를 대기 큐에 넣는다. 정해진 대기 시간이 지나면 브로커가 그 메시지를 작업 큐로 옮긴다.
     * 일시적인 오류로 실패한 작업을 나중에 다시 시도할 때 쓴다.
     */
    fun publishDelayed(jobId: Long)
}
