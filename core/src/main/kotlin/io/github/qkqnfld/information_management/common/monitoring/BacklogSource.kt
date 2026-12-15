package io.github.qkqnfld.information_management.common.monitoring

import java.time.LocalDateTime

/**
 * 밀린 일을 세는 쪽이 구현하는 계약. DB를 큐로 쓰는 곳마다 구현한다 (보낼 편지함, 더빙 작업, 탈퇴 후처리).
 *
 * 밀린 일: 접수했지만 아직 끝나지 않은 일. 다시 시도하려고 기다리는 일도 포함한다.
 *
 * 왜 인터페이스인가: 측정기(BacklogMetrics)가 각 도메인의 리포지토리를 직접 읽으면, 공용 코드가 도메인을 알게 된다.
 * 그래서 공용 코드는 이 계약만 정하고, 각 도메인이 자기 큐를 세는 구현을 Spring 빈으로 등록한다 (의존성 역전).
 * 의존 방향: 도메인 → 공용(이 인터페이스). 공용은 도메인을 모른다. WithdrawnMemberDataCleaner와 같은 구조다.
 *
 * 큐를 새로 만들면 이 계약의 구현을 하나 추가한다. 측정기와 지표의 이름은 고치지 않는다.
 */
interface BacklogSource {

    /**
     * 지표의 queue 태그에 넣는 이름. 구현마다 달라야 한다.
     * 한 번 정하면 바꾸지 않는다. 그래프와 경보가 이 이름으로 큐를 찾는다.
     */
    val queue: String

    /**
     * 지금 밀린 일을 센다. DB를 읽는다. 측정기가 주기마다 부른다.
     * @throws Exception 세지 못했을 때 (예: DB 장애). 측정기는 이 큐의 값을 "모름"으로 바꾼다.
     */
    fun measure(): Backlog
}

/**
 * 한 큐의 밀린 일을 한 번 센 결과.
 *
 * @property size 밀린 일의 수
 * @property oldestCreatedAt 밀린 일 가운데 가장 먼저 접수한 일의 접수 시각. 밀린 일이 없으면 null이다
 */
data class Backlog(
    val size: Long,
    val oldestCreatedAt: LocalDateTime?,
)
