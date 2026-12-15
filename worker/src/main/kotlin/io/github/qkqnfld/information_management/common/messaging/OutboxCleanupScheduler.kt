package io.github.qkqnfld.information_management.common.messaging

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 보낼 편지함의 정리 배치를 시작한다. 브로커로 보낸 지 오래된 메시지 행을 지운다.
 *
 * 이 클래스는 "언제 시작하는가"만 안다. 일의 내용(삭제, 보관 기간, 트랜잭션)은 Outbox(:core)에 있다.
 * 테스트는 Outbox.deleteOldPublished()를 직접 부른다.
 *
 * 주의: @Scheduled는 프로그램마다 실행된다. 이 클래스를 담은 프로그램을 여러 개 띄우면 같은 삭제를 프로그램마다 실행한다.
 * 삭제는 여러 번 해도 결과가 같으므로 해가 없다 (RefreshTokenCleanupScheduler와 같다).
 */
@Component
class OutboxCleanupScheduler(
    private val outbox: Outbox,
) {

    private val log = LoggerFactory.getLogger(OutboxCleanupScheduler::class.java)

    /**
     * 매일 새벽 4시 30분에, 보낸 지 보관 기간이 지난 메시지를 지운다.
     *
     * 4시 30분인 이유: 트래픽이 가장 적은 시간대다. refresh 토큰 정리(4시)와 겹치지 않게 30분 뒤로 잡았다.
     * zone을 명시하는 이유: 서버의 시스템 시간대는 보통 UTC다. 명시하지 않으면 한국 시간 낮 1시 30분에 돈다.
     */
    @Scheduled(cron = "0 30 4 * * *", zone = "Asia/Seoul")
    fun deleteOldPublishedMessages() {
        val deleted = outbox.deleteOldPublished()
        log.info("보관 기간이 지난 메시지 {}건 정리 완료", deleted)
    }
}
