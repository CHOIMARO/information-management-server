package io.github.qkqnfld.information_management

import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.core.env.Environment
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 요청을 받는 프로그램(api-server)의 구성 테스트.
 * 이 프로그램이 요청은 받고, 백그라운드 일은 시작하지 않는지 검증한다.
 *
 * 무엇을 하는지는 담은 모듈(:core, :api)이 정한다. 그래서 프로그램을 실제로 띄워서 확인한다.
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
        // 테스트 전용 키. 실제 실행에서는 환경변수 JWT_SECRET이 필수다
        "jwt.secret=api-server-test-only-secret-key-0123456789-abcdef",
        // 0은 "비어 있는 포트를 아무거나"다
        "management.server.port=0",
        // 브로커의 포트를 접속할 수 없는 값으로 바꾼다. 개발자의 컴퓨터에 브로커가 떠 있어도 결과가 같다
        "spring.rabbitmq.port=1",
        // 밀린 일을 자동으로 세지 않게 막는다 (1시간 뒤 첫 실행)
        "monitoring.backlog.initial-delay-ms=3600000",
    ],
)
class ApiServerTest {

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
    fun `요청을 받는다`() {
        // 공개 API
        assertEquals(200, get(serverPort, "/dubbing-options").statusCode())
        // 로그인이 필요한 API. 토큰이 없으면 거절한다 (Spring Security가 동작한다)
        assertEquals(401, get(serverPort, "/members/me").statusCode())
        // 헬스 체크
        assertEquals(200, get(serverPort, "/readyz").statusCode())
    }

    @Test
    fun `주기 작업은 밀린 일 세기 하나뿐이다`() {
        val response = get(managementPort, "/actuator/scheduledtasks")
        assertEquals(200, response.statusCode())

        val body = json(response)
        val targets = listOf("fixedDelay", "fixedRate", "cron", "custom").flatMap { kind ->
            body[kind].toList().map { it["runnable"]["target"].asString() }
        }
        // 다른 주기 작업이 보이면, 백그라운드 일을 시작하는 코드가 :core나 :api에 들어간 것이다. 그 코드는 :worker에 둔다.
        // :core에 주기 작업을 추가했으면 이 프로그램의 spring.task.scheduling.pool.size도 함께 올린다.
        assertEquals(1, targets.size, targets.toString())
        assertTrue(targets.single().endsWith("BacklogMetrics.sample"), targets.toString())
        assertEquals("1", environment.getProperty("spring.task.scheduling.pool.size"))
    }

    @Test
    fun `메시지 리스너가 없다`() {
        val registry = applicationContext.getBean(RabbitListenerEndpointRegistry::class.java)
        assertTrue(registry.listenerContainers.isEmpty(), registry.listenerContainers.toString())
    }

    @Test
    fun `백그라운드 일을 시작하는 클래스가 이 프로그램에 없다`() {
        val workerClasses = listOf(
            "dubbing.application.DubbingJobWorker",
            "dubbing.application.DubbingStuckJobScheduler",
            "member.application.WithdrawalTaskWorker",
            "member.application.RefreshTokenCleanupScheduler",
            "common.messaging.OutboxCleanupScheduler",
            "common.messaging.OutboxRelayScheduler",
            "common.config.SchedulerLockConfig",
        )
        for (name in workerClasses) {
            // 클래스가 jar에 없다. 설정으로 끈 것이 아니다
            assertFailsWith<ClassNotFoundException>(name) { Class.forName("$BASE_PACKAGE.$name") }
        }
        // 주기 작업의 잠금(ShedLock)도 없다. 그 라이브러리는 :worker만 쓴다
        assertFailsWith<ClassNotFoundException> { Class.forName("net.javacrumbs.shedlock.core.LockProvider") }
    }

    @Test
    fun `담은 모듈의 설정 파일만 읽는다`() {
        // :core의 설정 (core-defaults.properties)
        assertEquals("health,scheduledtasks,metrics,prometheus", environment.getProperty("management.endpoints.web.exposure.include"))
        // :api의 설정 (api-defaults.properties)
        assertEquals("/memos/**,/tags/**", environment.getProperty("springdoc.paths-to-exclude"))
        // :worker의 설정 (worker-defaults.properties)은 읽지 않는다. 이 프로그램은 그 모듈을 담지 않았다
        assertNull(environment.getProperty("outbox.relay.fixed-delay-ms"))
    }

    @Test
    fun `관리 포트는 공개 포트와 다르다`() {
        assertNotEquals(serverPort, managementPort)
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
