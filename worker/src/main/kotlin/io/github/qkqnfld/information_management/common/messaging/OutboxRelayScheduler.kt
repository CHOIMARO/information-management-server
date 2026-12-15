package io.github.qkqnfld.information_management.common.messaging

import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 보낼 편지함의 주기 전달. 전달자(OutboxRelay)를 주기마다 부른다.
 *
 * 전달자가 메시지를 보내는 계기는 두 가지다 (OutboxRelay 참고). 이 클래스는 그중 주기 실행을 맡는다.
 * - 커밋 직후 전달은 메시지를 저장한 프로그램 안에서 일어난다. 그래서 전달자는 :core에 있다.
 * - 주기 실행은 백그라운드 일이다. 그래서 이 클래스는 :worker에 있고, 작업 쪽을 담은 프로그램에서만 돈다.
 *
 * 요청만 받는 프로그램(api-server)이 커밋 직후에 보내지 못한 메시지도 이 주기 실행이 보낸다.
 * 메시지는 DB에 있고, 전달자는 어느 프로그램이 저장한 메시지인지 구분하지 않는다.
 */
@Component
class OutboxRelayScheduler(
    private val outboxRelay: OutboxRelay,
) {

    /**
     * 보낼 때가 된 메시지를 모두 보낸다.
     * fixedDelay: 이전 실행이 끝난 뒤 지정한 시간(기본 10초)이 지나면 다시 실행한다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막고, 필요할 때 OutboxRelay.relay()를 직접 부른다.
     */
    @Scheduled(
        fixedDelayString = "\${outbox.relay.fixed-delay-ms:10000}",
        initialDelayString = "\${outbox.relay.initial-delay-ms:5000}",
    )
    fun relayPending() {
        outboxRelay.relay()
    }
}
