package io.github.qkqnfld.information_management

import io.github.qkqnfld.information_management.common.messaging.OutboxCleanupScheduler
import io.github.qkqnfld.information_management.dubbing.application.DubbingStuckJobScheduler
import io.github.qkqnfld.information_management.member.application.RefreshTokenCleanupScheduler
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 백그라운드 일을 하는 프로그램(worker-server)의 구성 테스트.
 * 이 프로그램이 백그라운드 일은 시작하고, 앱의 요청에는 응답하지 않는지 검증한다.
 *
 * 무엇을 하는지는 담은 모듈(:core, :worker)이 정한다. 그래서 프로그램을 실제로 띄워서 확인한다.
 * 기능 하나하나의 동작은 여기서 보지 않는다. 그 테스트는 all-in-one 모듈에 있다.
 *
 * 이 모듈에는 테스트용 application.properties가 없다. 실제 설정 파일(main)을 읽고 아래 값만 바꾼다.
 * 그래서 이 테스트는 모듈의 설정 파일을 가져오는 것(spring.config.import)도 함께 확인한다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        // Testcontainers가 PostgreSQL 컨테이너를 띄운다 (Docker 필요)
        "spring.datasource.url=jdbc:tc:postgresql:17:///memodb",
        "spring.datasource.driver-class-name=org.testcontainers.jdbc.ContainerDatabaseDriver",
        // 테스트 전용 키. 이 프로그램은 토큰을 발급하지 않지만 :core의 Bean이 이 값을 요구한다
        "jwt.secret=worker-server-test-only-secret-key-0123456789-abcdef",
        // 0은 "비어 있는 포트를 아무거나"다
        "management.server.port=0",
        // 브로커의 포트를 접속할 수 없는 값으로 바꾸고, 리스너가 자동으로 시작하지 않게 막는다.
        // 개발자의 컴퓨터에 브로커가 떠 있어도 이 테스트는 그 브로커의 메시지를 받지 않는다
        "spring.rabbitmq.port=1",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        // 주기 작업이 자동으로 돌지 않게 막는다 (1시간 뒤 첫 실행). 목록에는 그대로 보인다
        "dubbing.worker.initial-delay-ms=3600000",
        "withdrawal.worker.initial-delay-ms=3600000",
        "outbox.relay.initial-delay-ms=3600000",
        "monitoring.backlog.initial-delay-ms=3600000",
    ],
)
class WorkerServerTest {

    @LocalServerPort
    private var serverPort: Int = 0

    @LocalManagementPort
    private var managementPort: Int = 0

    @Autowired
    private lateinit var applicationContext: ApplicationContext

    @Autowired
    private lateinit var environment: Environment

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    private val http: HttpClient = HttpClient.newHttpClient()

    @Test
    fun `앱의 요청에 응답하지 않는다`() {
        // 컨트롤러가 하나도 없다
        assertTrue(applicationContext.getBeansWithAnnotation(RestController::class.java).isEmpty())
        // 공개 API도, 로그인이 필요한 API도 없는 주소다
        for (path in listOf("/dubbing-options", "/members/me", "/auth/refresh", "/v3/api-docs", "/swagger-ui.html", "/test.html")) {
            assertEquals(404, get(serverPort, path).statusCode(), path)
        }
    }

    @Test
    fun `공개 포트에는 헬스 체크만 있고 운영 정보는 관리 포트에 있다`() {
        for (path in listOf("/livez", "/readyz")) {
            val response = get(serverPort, path)
            assertEquals(200, response.statusCode(), path)
            assertEquals("UP", json(response)["status"].asString(), path)
        }
        // 이 프로그램에는 Spring Security가 없다. 공개 포트에 운영 정보가 없는 것이 보호 장치다
        for (path in listOf("/actuator", "/actuator/health", "/actuator/scheduledtasks", "/actuator/prometheus")) {
            assertEquals(404, get(serverPort, path).statusCode(), path)
        }
        assertEquals(200, get(managementPort, "/actuator/prometheus").statusCode())
        assertNotEquals(serverPort, managementPort)
    }

    @Test
    fun `주기 작업 여섯 개가 모두 이 프로그램에 있다`() {
        val response = get(managementPort, "/actuator/scheduledtasks")
        assertEquals(200, response.statusCode())

        val body = json(response)
        val targets = listOf("fixedDelay", "fixedRate", "cron", "custom").flatMap { kind ->
            body[kind].toList().map { it["runnable"]["target"].asString() }
        }
        val expected = listOf(
            "WithdrawalTaskWorker.processNext",
            "OutboxRelayScheduler.relayPending",
            "DubbingStuckJobScheduler.republishStuckJobs",
            "RefreshTokenCleanupScheduler.deleteExpiredTokens",
            "OutboxCleanupScheduler.deleteOldPublishedMessages",
            "BacklogMetrics.sample",
        )
        for (name in expected) {
            assertTrue(targets.any { it.endsWith(name) }, "$name 이 목록에 없다: $targets")
        }
        assertEquals(expected.size, targets.size, targets.toString())
        // 주기 작업을 추가하면 이 프로그램의 spring.task.scheduling.pool.size도 함께 올린다
        assertEquals(expected.size.toString(), environment.getProperty("spring.task.scheduling.pool.size"))
    }

    @Test
    fun `한 번만 하면 되는 주기 작업은 잠금을 잡고 실행한다`() {
        // 시작하는 쪽의 메서드를 한 번씩 부른다. 잠금이 걸려 있으면 shedlock 테이블에 그 이름의 행이 생긴다.
        // 이 프로그램의 실제 설정으로 확인한다 (잠금 설정, 프록시, V9의 테이블).
        applicationContext.getBean(RefreshTokenCleanupScheduler::class.java).deleteExpiredTokens()
        applicationContext.getBean(OutboxCleanupScheduler::class.java).deleteOldPublishedMessages()
        applicationContext.getBean(DubbingStuckJobScheduler::class.java).republishStuckJobs()

        val names = JdbcTemplate(applicationContext.getBean(DataSource::class.java))
            .queryForList("select name from shedlock order by name", String::class.java)
        assertEquals(listOf("dubbing-stuck-job-check", "outbox-cleanup", "refresh-token-cleanup"), names)

        // 잠금을 잡은 횟수가 이 프로그램의 지표로 나온다 (건너뛴 실행도 실행 기록에는 SUCCESS라서 이 값으로 구분한다)
        val metrics = get(managementPort, "/actuator/prometheus").body().lines()
        for (name in names) {
            assertTrue(
                metrics.any { it.startsWith("shedlock_lock_acquired_total{") && it.contains("lock_name=\"$name\"") && it.trim().endsWith(" 1.0") },
                "shedlock_lock_acquired_total{lock_name=\"$name\"} 1.0 줄이 없다",
            )
        }
    }

    @Test
    fun `더빙 작업 큐를 듣는 리스너가 있다`() {
        val registry = applicationContext.getBean(RabbitListenerEndpointRegistry::class.java)
        val queues = registry.listenerContainers.flatMap { (it as AbstractMessageListenerContainer).queueNames.toList() }
        assertEquals(listOf("dubbing.jobs"), queues)
    }

    @Test
    fun `요청을 받는 코드와 그 라이브러리가 이 프로그램에 없다`() {
        val absent = listOf(
            // :api 모듈의 클래스
            "$BASE_PACKAGE.common.security.SecurityConfig",
            "$BASE_PACKAGE.common.presentation.GlobalExceptionHandler",
            "$BASE_PACKAGE.dubbing.presentation.DubbingJobController",
            // :api 모듈만 쓰는 라이브러리 (Spring Security, API 문서)
            "org.springframework.security.web.SecurityFilterChain",
            "org.springdoc.core.configuration.SpringDocConfiguration",
        )
        for (name in absent) {
            // 클래스가 jar에 없다. 설정으로 끈 것이 아니다
            assertFailsWith<ClassNotFoundException>(name) { Class.forName(name) }
        }
    }

    @Test
    fun `담은 모듈의 설정 파일만 읽는다`() {
        // :core의 설정 (core-defaults.properties)
        assertEquals("health,scheduledtasks,metrics,prometheus", environment.getProperty("management.endpoints.web.exposure.include"))
        // :worker의 설정 (worker-defaults.properties)
        assertEquals("10000", environment.getProperty("outbox.relay.fixed-delay-ms"))
        // :api의 설정 (api-defaults.properties)은 읽지 않는다. 이 프로그램은 그 모듈을 담지 않았다
        assertNull(environment.getProperty("springdoc.paths-to-exclude"))
    }

    private fun get(port: Int, path: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun json(response: HttpResponse<String>): JsonNode = objectMapper.readTree(response.body())

    private companion object {
        const val BASE_PACKAGE = "io.github.qkqnfld.information_management"
    }
}
