package io.github.qkqnfld.information_management.common.messaging

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime

/**
 * 보낼 편지함의 정리 배치. 브로커로 보낸 지 오래된 메시지 행을 지운다.
 *
 * 전달자(OutboxRelay)는 보낸 행을 지우지 않고 보낸 시각만 기록한다.
 * 그래서 메시지를 보낼 때마다 행이 하나씩 쌓인다. 이 배치가 없으면 테이블이 끝없이 커진다.
 *
 * 보낸 행을 바로 지우지 않고 며칠 보관하는 이유: 문제가 생겼을 때 "그 메시지가 언제 나갔는지"를 확인하기 위해서다.
 *
 * 주의: @Scheduled는 서버 프로세스마다 실행된다. 서버가 여러 대면 같은 삭제를 서버마다 실행한다.
 * 삭제는 여러 번 해도 결과가 같으므로 해가 없다 (RefreshTokenCleanupScheduler와 같다).
 */
@Component
class OutboxCleanupScheduler(
    private val outboxMessageRepository: OutboxMessageRepository,
    @Value("\${outbox.cleanup.retention-days:7}") private val retentionDays: Long,
) {

    private val log = LoggerFactory.getLogger(OutboxCleanupScheduler::class.java)

    /**
     * 매일 새벽 4시 30분에, 보낸 지 보관 기간(기본 7일)이 지난 메시지를 지운다.
     * 아직 보내지 않은 메시지는 아무리 오래되어도 지우지 않는다. 그 메시지는 전달자가 보내야 한다.
     *
     * 4시 30분인 이유: 트래픽이 가장 적은 시간대다. refresh 토큰 정리(4시)와 겹치지 않게 30분 뒤로 잡았다.
     * zone을 명시하는 이유: 서버의 시스템 시간대는 보통 UTC다. 명시하지 않으면 한국 시간 낮 1시 30분에 돈다.
     */
    @Scheduled(cron = "0 30 4 * * *", zone = "Asia/Seoul")
    @Transactional
    fun deleteOldPublishedMessages() {
        val deleted = outboxMessageRepository.deletePublishedBefore(LocalDateTime.now().minusDays(retentionDays))
        log.info("보낸 지 {}일이 지난 메시지 {}건 정리 완료", retentionDays, deleted)
    }
}
