package io.github.qkqnfld.information_management.common.config

import io.micrometer.core.instrument.MeterRegistry
import net.javacrumbs.shedlock.core.LockProvider
import net.javacrumbs.shedlock.core.LockingTaskExecutorListener
import net.javacrumbs.shedlock.micrometer.MicrometerLockingTaskExecutorListener
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import javax.sql.DataSource

/**
 * 주기 작업의 잠금 설정 (ShedLock).
 *
 * 풀려는 문제: @Scheduled는 프로그램마다 실행된다. 주기 작업을 담은 프로그램을 여러 개 띄우면 같은 작업이 그 수만큼 돈다.
 *
 * 주기 작업마다 맞는 장치가 다르다. 이 잠금은 "한 번만 하면 되는 일"에만 쓴다.
 * - 나눠서 하는 일 (탈퇴 후처리, 보낼 편지함의 주기 전달): 잠금을 걸지 않는다. 행을 나눠 갖는다 (for update skip locked).
 *   프로그램을 늘리면 처리량이 늘어야 하기 때문이다.
 * - 프로그램마다 해야 하는 일 (밀린 일 세기): 잠금을 걸지 않는다. 센 값이 그 프로그램의 메모리에 있다.
 * - 한 번만 하면 되는 일 (더빙 점검, 정리 배치 둘): @SchedulerLock을 붙인다.
 *
 * 동작: @SchedulerLock이 붙은 메서드를 부르면 ShedLock이 먼저 shedlock 테이블에서 그 이름의 잠금을 잡는다 (V9).
 * 잡으면 메서드를 실행한다. 다른 프로그램이 쥐고 있으면 실행하지 않고 돌아온다. 기다렸다가 실행하지 않는다.
 * 메서드를 직접 불러도 같다. 그래서 테스트는 @SchedulerLock이 붙은 메서드가 아니라 일의 내용을 부른다.
 *
 * 잠금은 "두 프로그램이 동시에 실행하지 않는다"만 보장한다. 실행 중에 프로그램이 멈추면 그 일은 다음 회차에 다시 실행된다.
 * 그래서 잠금을 건 작업도 두 번 실행되어도 안전하게 유지한다.
 *
 * 이 설정은 :worker에 있다. 잠금을 쓰는 코드가 모두 :worker에 있기 때문이다.
 * 테이블은 :core의 Flyway가 만든다. 스키마의 변경은 모두 그곳에 있다.
 *
 * @EnableSchedulerLock: @SchedulerLock을 켠다.
 * defaultLockAtMostFor: @SchedulerLock에 lockAtMostFor를 적지 않았을 때 쓰는 값. 모든 선언에 직접 적으므로 예비 값이다.
 */
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "10m")
class SchedulerLockConfig {

    /**
     * 잠금을 DB의 shedlock 테이블에 둔다.
     *
     * withTransactionManager: 잠금의 SQL을 작업의 트랜잭션과 다른, 새 트랜잭션에서 실행한다.
     * 이 프로젝트의 트랜잭션 관리자는 JPA의 것이다. ShedLock은 그 경우에 트랜잭션 관리자를 직접 넘기라고 한다.
     *
     * usingDbTime: 잠금의 시각을 DB의 시계(UTC)로 잡는다. 프로그램마다 시계가 조금씩 다르기 때문이다.
     * 모든 프로그램이 함께 보는 시계는 DB의 시계 하나다.
     */
    @Bean
    fun lockProvider(dataSource: DataSource, transactionManager: PlatformTransactionManager): LockProvider =
        JdbcTemplateLockProvider(
            JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(JdbcTemplate(dataSource))
                .withTransactionManager(transactionManager)
                .usingDbTime()
                .build(),
        )

    /**
     * 잠금의 결과를 지표로 낸다 (Micrometer). ShedLock이 이 빈을 찾아서 잠금을 시도할 때마다 부른다.
     *
     * 필요한 이유: 잠금을 잡지 못해 건너뛴 실행도 Actuator의 실행 기록에는 SUCCESS다.
     * 그 기록으로는 "이 프로그램이 실제로 실행했는가"와 "아무도 실행하지 않는가"를 알 수 없다.
     *
     * 지표 (모두 lock.name 태그로 잠금을 구분한다):
     * - shedlock.lock.attempts: 잠금을 시도한 횟수
     * - shedlock.lock.acquired: 잠금을 잡은 횟수 (이 프로그램이 실행했다)
     * - shedlock.lock.not.acquired: 잡지 못한 횟수 (다른 프로그램이 쥐고 있어서 건너뛰었다)
     * - shedlock.execution.duration: 실행에 걸린 시간
     * - shedlock.execution.active: 지금 실행 중인 수
     * 값은 프로그램마다 따로 센다. 모든 프로그램의 "잡은 횟수"를 더한 값이 작업이 실제로 실행된 횟수다.
     *
     * registerMetricsFor: 지표를 시작할 때 0으로 만들어 둔다. 하지 않으면 첫 실행 전에는 지표가 없다.
     * 하루에 한 번 도는 작업은 새벽 4시까지 지표가 없게 된다. "없다"와 "0번이다"는 경보 규칙에서 다르게 다뤄진다.
     */
    @Bean
    fun lockingTaskExecutorListener(meterRegistry: MeterRegistry): LockingTaskExecutorListener =
        MicrometerLockingTaskExecutorListener(meterRegistry).apply {
            registerMetricsFor(*LOCK_NAMES.toTypedArray())
        }

    companion object {
        /**
         * 잠금의 이름 전체. 지표를 미리 만들어 두는 데 쓴다.
         * @SchedulerLock을 새로 붙이면 그 이름을 여기에 추가한다. 빠지면 SchedulerLockTest가 실패한다.
         */
        val LOCK_NAMES = listOf("dubbing-stuck-job-check", "refresh-token-cleanup", "outbox-cleanup")
    }
}
