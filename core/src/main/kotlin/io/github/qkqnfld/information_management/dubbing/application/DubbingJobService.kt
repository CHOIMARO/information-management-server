package io.github.qkqnfld.information_management.dubbing.application

import io.github.qkqnfld.information_management.common.messaging.Outbox
import io.github.qkqnfld.information_management.dubbing.domain.CustomVoiceNotFoundException
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJob
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJobNotFoundException
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJobStatus
import io.github.qkqnfld.information_management.dubbing.domain.PresetVoice
import io.github.qkqnfld.information_management.dubbing.infrastructure.AudioStorage
import io.github.qkqnfld.information_management.dubbing.infrastructure.CustomVoiceRepository
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsVoice
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime

/**
 * 더빙 작업의 생성·조회·삭제와 상태 변경을 담당한다 (트랜잭션 경계).
 * 실제 합성과 업로드는 DubbingJobWorker가 트랜잭션 밖에서 한다.
 * 이 클래스는 그 앞뒤의 짧은 트랜잭션(작업 가져오기, 결과 기록)만 제공한다.
 */
@Service
@Transactional(readOnly = true)
class DubbingJobService(
    private val dubbingJobRepository: DubbingJobRepository,
    private val customVoiceRepository: CustomVoiceRepository,
    private val audioStorage: AudioStorage,
    private val outbox: Outbox,
    @Value("\${dubbing.worker.max-attempts:3}") private val maxAttempts: Int,
    @Value("\${dubbing.worker.stale-after-minutes:5}") private val staleAfterMinutes: Long,
    @Value("\${dubbing.worker.pending-idle-seconds:20}") private val pendingIdleSeconds: Long,
    // 작업의 기한이다. 접수한 뒤 이 시간이 지나면 새 시도를 시작하지 않고 FAILED로 끝낸다.
    @Value("\${dubbing.worker.deadline-seconds:120}") deadlineSeconds: Long,
    // 대기 큐의 TTL과 같은 값이다 (DubbingQueueConfig). 다시 시도하기 전에 기다리는 시간이다.
    @Value("\${dubbing.queue.retry-delay-ms:10000}") private val retryDelayMs: Long,
    meterRegistry: MeterRegistry,
) {

    private val log = LoggerFactory.getLogger(DubbingJobService::class.java)

    private val deadline: Duration = Duration.ofSeconds(deadlineSeconds)

    /**
     * FAILED로 끝난 작업의 수. 끝난 이유마다 따로 센다 (reason 태그).
     * 경보 규칙 DubbingJobsFailing이 이 지표에 기댄다 (monitoring/prometheus/alerts.yml).
     *
     * 기한을 넣으면 멈춘 작업이 FAILED로 바뀐다. 밀린 일의 지표는 FAILED를 세지 않는다.
     * 그래서 이 지표가 없으면 "작업이 계속 기한을 넘긴다"는 문제가 보이지 않는다.
     *
     * 지표는 시작할 때 0으로 만들어 둔다. 첫 실패 때 지표가 새로 생기면 Prometheus가 그 한 건을 늘어난 양으로 세지 못한다.
     * 값은 프로그램마다 따로이고 재시작하면 0이 된다. 트랜잭션이 커밋되기 전에 센다 (커밋이 실패하면 한 건을 더 센다).
     */
    private val failedCounters: Map<String, Counter> = FAILURE_REASONS.associateWith { reason ->
        Counter.builder(FAILED_METRIC)
            .description("FAILED로 끝난 더빙 작업의 수")
            .tag("reason", reason)
            .register(meterRegistry)
    }

    // ==================== 앱 요청 처리 ====================

    /**
     * 더빙 작업을 PENDING 상태로 접수한다. 실제 처리는 Worker가 나중에 한다.
     * 내 목소리를 지정했다면 그 목소리의 주인인지 먼저 확인한다.
     *
     * 접수한 작업의 id를 보낼 편지함(Outbox)에 넣는다 (메시지 큐 실습 5단계).
     * 작업과 메시지를 같은 트랜잭션으로 저장한다. 그래서 "작업은 있는데 메시지가 없는" 경우가 생기지 않는다.
     * 커밋된 뒤에 전달자(OutboxRelay)가 그 메시지를 작업 큐로 보내고, Worker가 받아서 처리를 시작한다.
     */
    @Transactional
    fun create(memberId: Long, text: String, presetVoice: PresetVoice?, customVoiceId: Long?, speed: Double): DubbingJobResult {
        if (customVoiceId != null) {
            customVoiceRepository.findByIdAndMemberId(customVoiceId, memberId)
                ?: throw CustomVoiceNotFoundException(customVoiceId)
        }
        val job = dubbingJobRepository.save(
            DubbingJob(memberId = memberId, text = text, presetVoice = presetVoice, customVoiceId = customVoiceId, speed = speed),
        )
        // 메시지에는 id만 담는다. 작업의 내용과 상태는 DB(dubbing_jobs)가 가진다.
        outbox.add(DubbingQueueConfig.DUBBING_JOB_QUEUE, job.id.toString())
        return DubbingJobResult(job = job, audioUrl = null)
    }

    /** 내 작업 단건 조회. 남의 작업은 존재하더라도 404로 응답한다 (리소스 존재 은닉). */
    fun findById(memberId: Long, id: Long): DubbingJobResult {
        return toResult(findOwnedJob(memberId, id))
    }

    fun findAll(memberId: Long, pageable: Pageable): Page<DubbingJobResult> {
        return dubbingJobRepository.findAllByMemberId(memberId, pageable).map { toResult(it) }
    }

    /**
     * 작업과 결과 파일을 함께 삭제한다.
     * S3 삭제가 실패하면 예외로 트랜잭션이 롤백되어 DB 행이 남는다. 그래서 사용자가 다시 삭제할 수 있다.
     */
    @Transactional
    fun delete(memberId: Long, id: Long) {
        val job = findOwnedJob(memberId, id)
        dubbingJobRepository.delete(job)
        job.audioKey?.let { audioStorage.delete(it) }
    }

    /**
     * 탈퇴한 회원의 작업과 결과 파일을 모두 지운다 (DubbingDataCleaner가 부른다).
     * S3 삭제가 하나라도 실패하면 트랜잭션이 롤백되고, 탈퇴 Worker가 나중에 처음부터 다시 부른다.
     * S3 삭제는 멱등이라 이미 지운 파일을 다시 지워도 괜찮다.
     *
     * 처리 중(PROCESSING)인 작업도 지운다. Worker가 그 뒤에 결과를 올려도
     * complete()가 작업을 찾지 못하므로 Worker가 방금 올린 파일을 지운다.
     */
    @Transactional
    fun deleteAllOfMember(memberId: Long) {
        val jobs = dubbingJobRepository.findAllByMemberId(memberId)
        jobs.mapNotNull { it.audioKey }.forEach { audioStorage.delete(it) }
        dubbingJobRepository.deleteAll(jobs)
    }

    // ==================== Worker 전용 ====================

    /**
     * 점검용. 오래 멈춘 작업의 id를 오래된 것부터 찾는다.
     * 찾기만 하고 상태는 바꾸지 않는다. Worker가 이 id들을 큐에 다시 넣는다.
     *
     * 보낼 편지함이 "보내지 못한 메시지"를 책임진다. 이 점검은 그 뒤에 생기는 문제의 마지막 안전망이다.
     * - 브로커로 나간 메시지가 처리되지 못하고 사라진 경우 (예: DB 장애로 리스너가 메시지를 거절해 DLQ로 간 경우)
     * - 처리 도중 서버가 멈춰 작업이 PROCESSING에 남은 경우
     *
     * 기준 시간은 둘이고 제약이 다르다.
     * - PENDING (pending-idle-seconds): 짧게 잡는다. 큐에서 기다리는 작업에 메시지를 한 번 더 보내도 받는 쪽이 버린다.
     *   다시 시도하려고 기다리는 작업은 다음 시도 시각부터 잰다. 그 시각 전에는 메시지가 대기 큐에 있다.
     * - PROCESSING (stale-after-minutes): 시도 한 번의 최대 시간보다 길게 잡는다. 짧으면 같은 작업을 두 번 합성한다.
     *
     * 기한이 지난 작업은 찾지 않는다. 그 작업은 failExpiredJobs가 FAILED로 끝낸다.
     *
     * 한 번에 찾는 개수에 한도를 둔다. 메시지를 한꺼번에 쏟아 넣지 않기 위해서다.
     */
    fun findStuckJobIds(now: LocalDateTime = LocalDateTime.now()): List<Long> {
        return dubbingJobRepository.findStuckJobIds(
            pendingIdleBefore = now.minusSeconds(pendingIdleSeconds),
            staleBefore = now.minusMinutes(staleAfterMinutes),
            expiredBefore = now.minus(deadline),
            limit = REPUBLISH_BATCH_SIZE,
        )
    }

    /**
     * 점검용. 기한이 지났고 지금 아무도 처리하지 않는 작업을 FAILED로 끝낸다.
     *
     * 기한은 "접수한 뒤 이 시간이 지나면 새 시도를 시작하지 않는다"는 규칙이다 (dubbing.worker.deadline-seconds).
     * 기한이 지난 작업에 메시지가 오면 claim이 그 작업을 끝낸다. 메시지가 오지 않는 작업은 이 점검이 끝낸다.
     * - PENDING인 작업: 끝낸다. 시작한 시도가 없다.
     * - 방금 PROCESSING이 된 작업: 건드리지 않는다. 그 시도는 진행 중일 수 있다. 끊어도 합성의 비용은 이미 썼다.
     * - PROCESSING에 오래 남은 작업 (stale-after-minutes): 끝낸다. 처리하던 서버가 멈췄다고 본다.
     *
     * FAILED는 끝난 상태다. 그 뒤에 그 작업의 메시지가 와도 claim이 가져가지 않는다.
     * 그래서 사용자가 같은 내용을 다시 요청해도 옛 작업이 뒤늦게 합성되지 않는다.
     *
     * 한 번에 끝내는 개수에 한도를 둔다. 트랜잭션을 길게 잡지 않기 위해서다. 남은 작업은 다음 점검이 끝낸다.
     *
     * @return FAILED로 끝낸 작업의 수
     */
    @Transactional
    fun failExpiredJobs(now: LocalDateTime = LocalDateTime.now()): Int {
        val jobs = dubbingJobRepository.findExpiredForUpdate(
            expiredBefore = now.minus(deadline),
            staleBefore = now.minusMinutes(staleAfterMinutes),
            limit = EXPIRE_BATCH_SIZE,
        )
        if (jobs.isEmpty()) return 0
        log.warn("기한이 지난 작업을 실패로 끝냄: jobIds={}", jobs.map { it.id })
        jobs.forEach { fail(it, REASON_DEADLINE, expiredReason(it.failureReason), now) }
        return jobs.size
    }

    /**
     * 메시지로 받은 작업 id의 작업을 가져와 PROCESSING으로 바꾼다.
     * 엔티티 대신 값 사본(DubbingTask)을 반환한다. Worker는 트랜잭션 밖에서 일하기 때문이다.
     *
     * 메시지는 신호일 뿐이고 기준은 DB의 상태다. 그래서 작업이 PENDING일 때 가져온다.
     * PROCESSING인 작업은 그 작업을 처리하던 서버가 멈췄다고 볼 수 있을 때만 가져온다.
     * - 처리를 시작한 지 오래되었다 (dubbing.worker.stale-after-minutes). 점검이 다시 보낸 메시지가 이 경우다.
     * - 브로커가 다시 전달한 메시지다 (redelivered). 그 메시지를 먼저 받은 서버가 확인 응답 없이 끊겼다는 뜻이다.
     *   드물게 먼저 받은 서버가 아직 살아 있을 수 있다. 그때는 같은 작업을 두 번 합성한다 (at-least-once).
     *
     * 다시 시도하려고 기다리는 작업은 다음 시도 시각(nextAttemptAt)이 지난 뒤에만 가져온다.
     * 그 시각 전에 온 메시지는 같은 작업의 중복 메시지다. 예: 발행 확인이 시간 초과되어 한 번 더 나간 메시지.
     * 그 메시지로 작업을 시작하면 대기 시간을 건너뛴다. 재시도 횟수를 순식간에 다 쓴다.
     * 그 메시지는 버리지 않고 대기 큐로 돌려보낸다. 서버끼리 시계가 조금 다르면,
     * 대기 시간을 다 기다린 메시지가 이 서버에서는 조금 이르게 보일 수 있다. 그 메시지를 버리면 작업이 멈춘다.
     *
     * 기한이 지난 작업은 시작하지 않고 FAILED로 끝낸다 (dubbing.worker.deadline-seconds).
     * 예: 작업 프로그램이 오래 내려가 있는 동안 큐에서 기다린 메시지. 그 요청을 기다리는 사용자는 이미 없다.
     *
     * @param redelivered 브로커가 다시 전달한 메시지인지
     * @return 가져온 작업의 사본. 이 메시지로 시작할 작업이 없으면 null (그 메시지는 끝내도 된다).
     *   작업이 없는 경우, 이미 다른 쪽이 가져간 경우, 아직 다음 시도 시각이 아닌 경우, 기한이 지난 경우다
     */
    @Transactional
    fun claim(jobId: Long, redelivered: Boolean, now: LocalDateTime = LocalDateTime.now()): DubbingTask? {
        val job = if (redelivered) {
            dubbingJobRepository.findUnfinishedByIdForUpdate(jobId)
        } else {
            dubbingJobRepository.findClaimableByIdForUpdate(jobId, staleBefore = now.minusMinutes(staleAfterMinutes))
        } ?: return null
        if (job.isExpired(deadline, now)) {
            // 새 시도를 시작하지 않는다. 이 메시지는 끝낸다.
            log.warn("기한이 지난 작업을 실패로 끝냄: jobId={}, createdAt={}", jobId, job.createdAt)
            fail(job, REASON_DEADLINE, expiredReason(job.failureReason), now)
            return null
        }
        if (job.isWaitingForRetry(now)) {
            // 이 메시지는 끝낸다. 대신 대기 큐로 갈 메시지를 넣는다. 대기 시간이 지나면 다시 온다.
            outbox.add(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId.toString())
            log.info("아직 다음 시도 시각이 아님. 메시지를 대기 큐로 돌려보냄: jobId={}, nextAttemptAt={}", jobId, job.nextAttemptAt)
            return null
        }
        if (job.status == DubbingJobStatus.PROCESSING) {
            log.warn("처리 도중 끊긴 작업을 이어받음: jobId={}, attempts={}", jobId, job.attempts)
        }
        return startProcessing(job, now)
    }

    /** 잠근 작업을 PROCESSING으로 바꾸고 사본을 만든다. 처리할 수 없는 작업이면 FAILED로 끝내고 null을 반환한다. */
    private fun startProcessing(job: DubbingJob, now: LocalDateTime): DubbingTask? {
        // PROCESSING에 멈춰 있던 작업이 이미 한도만큼 시도했다면 더는 시도하지 않는다
        if (!job.hasAttemptsLeft(maxAttempts)) {
            fail(job, REASON_ATTEMPTS, "재시도 한도를 넘었습니다", now)
            return null
        }
        val voice = resolveVoice(job) ?: run {
            fail(job, REASON_VOICE_DELETED, "목소리가 삭제되었습니다", now)
            return null
        }
        job.start(now)
        return DubbingTask(
            jobId = job.id,
            memberId = job.memberId,
            attempt = job.attempts,
            text = job.text,
            voice = voice,
            speed = job.speed,
        )
    }

    /**
     * 결과 파일 업로드를 마친 작업을 완료 처리한다.
     *
     * 이 실행이 지금도 그 작업을 맡고 있을 때만 완료한다 (DubbingJob.isCurrentAttempt).
     * 같은 작업을 두 실행이 함께 처리하는 경우가 있다. 예: 합성하는 동안 브로커와의 연결이 끊겨서
     * 브로커가 메시지를 다른 서버에 다시 전달했다. 뒤에 시작한 실행이 작업을 이어받으면 시도 횟수가 오른다.
     * 먼저 시작한 실행이 늦게 끝나도, 그 실행의 시도 번호가 맞지 않으므로 여기서 거절한다.
     * 이런 번호를 펜싱 토큰이라고 부른다.
     *
     * 행을 잠그고 확인한다. 확인과 기록 사이에 다른 실행이 작업을 이어받지 못한다.
     *
     * @param attempt 이 실행의 시도 번호 (DubbingTask.attempt)
     * @return 완료하지 못했으면 false. 작업이 삭제되었다, 이미 끝났다, 다른 실행이 이어받았다 중 하나다.
     *   이때 부른 쪽이 올린 파일은 쓰이지 않는다. 부른 쪽이 그 파일을 지운다.
     */
    @Transactional
    fun complete(jobId: Long, attempt: Int, audioKey: String): Boolean {
        val job = dubbingJobRepository.findUnfinishedByIdForUpdate(jobId)
        if (job == null || !job.isCurrentAttempt(attempt)) {
            log.warn(
                "완료 처리를 건너뜀: jobId={}, attempt={}, 지금의 상태={}, 지금의 시도 횟수={}",
                jobId, attempt, job?.status, job?.attempts,
            )
            return false
        }
        job.complete(audioKey)
        return true
    }

    /**
     * 처리 실패를 기록한다.
     * 일시적인 오류이고 재시도 횟수가 남았으면 PENDING으로 되돌리고, 아니면 FAILED로 끝낸다.
     *
     * PENDING으로 되돌린 작업은 대기 큐로 갈 메시지를 보낼 편지함에 넣는다.
     * 상태 변경과 메시지를 같은 트랜잭션으로 저장한다. 그래서 "PENDING으로 되돌렸는데 메시지가 없는" 경우가 생기지 않는다.
     * 대기 시간이 지나면 브로커가 그 메시지를 작업 큐로 옮기고, 리스너가 다시 시도한다.
     * 시도 횟수는 메시지가 아니라 DB(attempts)가 센다. 그래서 FAILED가 된 작업에는 메시지를 넣지 않는다.
     *
     * 다음 시도 시각도 DB에 기록한다 (nextAttemptAt). 대기 큐는 "이 메시지"를 늦게 전달할 뿐이다.
     * 같은 작업의 다른 메시지(중복)는 막지 못한다. 그 메시지는 claim이 이 시각을 보고 막는다.
     *
     * 다음 시도 시각이 기한 뒤이면 기다리지 않고 지금 FAILED로 끝낸다. 기다려도 그 시도는 시작하지 못한다.
     *
     * 이 실행이 지금도 그 작업을 맡고 있을 때만 기록한다 (complete와 같은 확인).
     * 확인하지 않으면, 늦게 실패한 옛 실행이 이어받은 실행의 작업을 PENDING이나 FAILED로 바꾼다.
     *
     * @param attempt 이 실행의 시도 번호 (DubbingTask.attempt)
     */
    @Transactional
    fun recordFailure(
        jobId: Long,
        attempt: Int,
        reason: String,
        retryable: Boolean,
        now: LocalDateTime = LocalDateTime.now(),
    ) {
        val job = dubbingJobRepository.findUnfinishedByIdForUpdate(jobId)
        if (job == null || !job.isCurrentAttempt(attempt)) {
            log.warn(
                "실패 기록을 건너뜀: jobId={}, attempt={}, 지금의 상태={}, 지금의 시도 횟수={}, reason={}",
                jobId, attempt, job?.status, job?.attempts, reason,
            )
            return
        }
        val nextAttemptAt = now.plus(Duration.ofMillis(retryDelayMs))
        when {
            !retryable -> fail(job, REASON_ERROR, reason, now)
            !job.hasAttemptsLeft(maxAttempts) -> fail(job, REASON_ATTEMPTS, reason, now)
            job.isExpired(deadline, nextAttemptAt) -> fail(job, REASON_DEADLINE, expiredReason(reason), now)
            else -> {
                job.retryLater(reason, nextAttemptAt)
                // 메시지를 늦게 전달하는 일은 대기 큐의 설정(TTL)이 한다 (DubbingQueueConfig)
                outbox.add(DubbingQueueConfig.DUBBING_JOB_WAIT_QUEUE, jobId.toString())
            }
        }
    }

    /** 작업을 FAILED로 끝내고, 끝난 이유를 지표로 센다. 작업을 FAILED로 끝내는 곳은 모두 이 메서드를 거친다. */
    private fun fail(job: DubbingJob, metricReason: String, reason: String, now: LocalDateTime) {
        job.fail(reason, now)
        failedCounters.getValue(metricReason).increment()
    }

    /** 기한이 지나서 끝내는 작업의 실패 사유. 마지막 오류가 있으면 함께 남긴다 (운영 확인용). */
    private fun expiredReason(lastError: String?): String {
        return if (lastError == null) EXPIRED_MESSAGE else "$EXPIRED_MESSAGE (마지막 오류: $lastError)"
    }

    private fun resolveVoice(job: DubbingJob): TtsVoice? {
        job.presetVoice?.let { return TtsVoice.Preset(it) }
        val customVoiceId = job.customVoiceId ?: return null
        return customVoiceRepository.findByIdOrNull(customVoiceId)?.let { TtsVoice.Custom(it.providerVoiceId) }
    }

    private fun findOwnedJob(memberId: Long, id: Long): DubbingJob {
        return dubbingJobRepository.findByIdAndMemberId(id, memberId) ?: throw DubbingJobNotFoundException(id)
    }

    /** 완료된 작업에만 다운로드 URL을 붙인다. URL은 조회할 때마다 새로 발급한다. */
    private fun toResult(job: DubbingJob): DubbingJobResult {
        val audioUrl = job.audioKey
            ?.takeIf { job.status == DubbingJobStatus.COMPLETED }
            ?.let { audioStorage.createDownloadUrl(it) }
        return DubbingJobResult(job = job, audioUrl = audioUrl)
    }

    companion object {
        /** FAILED로 끝난 작업의 수를 세는 지표의 이름. Prometheus 형식에서는 dubbing_jobs_failed_total이 된다. */
        const val FAILED_METRIC = "dubbing.jobs.failed"

        /** 기한이 지났다 (지표의 reason 태그). */
        const val REASON_DEADLINE = "deadline"

        /** 일시적인 오류가 재시도 한도까지 이어졌다 (지표의 reason 태그). */
        const val REASON_ATTEMPTS = "attempts"

        /** 다시 시도해도 소용없는 오류다 (지표의 reason 태그). 예: 업체가 입력을 거절했다. */
        const val REASON_ERROR = "error"

        /** 처리하기 전에 사용자가 내 목소리를 지웠다 (지표의 reason 태그). */
        const val REASON_VOICE_DELETED = "voice-deleted"

        /** 지표의 reason 태그에 쓰는 값 전체. 값을 추가하면 이 목록에도 추가한다 (지표를 미리 만들어 둔다). */
        val FAILURE_REASONS = listOf(REASON_DEADLINE, REASON_ATTEMPTS, REASON_ERROR, REASON_VOICE_DELETED)

        private const val EXPIRED_MESSAGE = "기한이 지났습니다"

        /** 점검 한 번에 메시지를 다시 보내는 작업의 최대 개수. */
        private const val REPUBLISH_BATCH_SIZE = 20

        /** 점검 한 번에 FAILED로 끝내는 작업의 최대 개수. */
        private const val EXPIRE_BATCH_SIZE = 100
    }
}

/** 작업 조회 결과: 엔티티와, 완료된 작업이면 다운로드 URL. */
data class DubbingJobResult(
    val job: DubbingJob,
    val audioUrl: String?,
)

/**
 * Worker가 트랜잭션 밖에서 쓰는 작업 정보 사본.
 * 엔티티를 트랜잭션 밖으로 가져가지 않으려고 필요한 값만 복사한다.
 *
 * @property attempt 이 실행의 시도 번호 (1부터). 결과를 기록할 때 이 번호를 다시 넘긴다 (complete, recordFailure).
 *   그 사이에 다른 실행이 작업을 이어받았으면 번호가 맞지 않아서 기록이 거절된다.
 */
data class DubbingTask(
    val jobId: Long,
    val memberId: Long,
    val attempt: Int,
    val text: String,
    val voice: TtsVoice,
    val speed: Double,
)
