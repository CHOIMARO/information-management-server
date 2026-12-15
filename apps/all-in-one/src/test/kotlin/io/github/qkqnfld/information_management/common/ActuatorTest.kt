package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.security.ManagementPortGuard
import io.github.qkqnfld.information_management.support.TestMembers
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 서버 상태 확인(Actuator) 테스트.
 * 공개 포트에는 헬스 체크 두 개만 있고, 운영 정보는 관리 포트에만 있는지 검증한다.
 *
 * 포트가 두 개라서 MockMvc를 쓰지 않는다. 서버를 실제 포트에 띄우고 HTTP로 요청한다.
 * - RANDOM_PORT: 공개 포트와 관리 포트를 비어 있는 포트로 띄운다.
 * - 브로커의 포트를 접속할 수 없는 값(1)으로 바꾼다. 이 테스트에서 브로커는 항상 "내려감"이다.
 *   개발자의 컴퓨터에 브로커가 떠 있어도 결과가 같다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.rabbitmq.port=1"],
)
class ActuatorTest {

    /** 공개 포트. 앱이 쓰는 API가 있다. */
    @LocalServerPort
    private var serverPort: Int = 0

    /** 관리 포트. 운영 정보(Actuator)가 있다. */
    @LocalManagementPort
    private var managementPort: Int = 0

    @Autowired
    private lateinit var testMembers: TestMembers

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    private val http: HttpClient = HttpClient.newHttpClient()

    // ===================== 공개 포트 =====================

    @Test
    fun `공개 포트의 livez와 readyz는 로그인 없이 UP으로 응답한다`() {
        for (path in listOf("/livez", "/readyz")) {
            val response = get(serverPort, path)
            assertEquals(200, response.statusCode(), path)
            val body = json(response)
            assertEquals("UP", body["status"].asString(), path)
            // 상태만 보여 준다. 부품별 상태는 없다
            assertFalse(body.has("components"), path)
        }
    }

    @Test
    fun `공개 포트에는 Actuator가 없다`() {
        val token = testMembers.newMemberToken()
        for (path in listOf("/actuator/health", "/actuator/scheduledtasks", "/actuator")) {
            // 토큰이 없으면 다른 API와 같이 401이다
            assertEquals(401, get(serverPort, path).statusCode(), path)
            // 토큰이 있어도 없는 주소다
            assertEquals(404, get(serverPort, path, token).statusCode(), path)
        }
    }

    @Test
    fun `헬스 체크는 앱용 API 문서에 들어가지 않는다`() {
        val response = get(serverPort, "/v3/api-docs")
        assertEquals(200, response.statusCode())
        val paths = json(response)["paths"].propertyNames()
        assertTrue(paths.none { it.startsWith("/actuator") || it == "/livez" || it == "/readyz" }, paths.toString())
    }

    // ===================== 관리 포트 =====================

    @Test
    fun `브로커가 내려가면 관리 포트의 전체 상태는 DOWN이고 공개 포트의 readyz는 UP이다`() {
        // 전체 상태는 감시용이다. 브로커까지 본다. 어느 부품이 문제인지도 보여 준다
        val health = get(managementPort, "/actuator/health")
        assertEquals(503, health.statusCode())
        val body = json(health)
        assertEquals("DOWN", body["status"].asString())
        assertEquals("DOWN", body["components"]["rabbit"]["status"].asString())
        assertEquals("UP", body["components"]["db"]["status"].asString())

        // readyz는 로드밸런서용이다. 브로커가 없어도 서버는 요청을 받는다 (메시지는 보낼 편지함에 남는다)
        assertEquals(200, get(serverPort, "/readyz").statusCode())
    }

    @Test
    fun `관리 포트는 주기 작업의 목록을 로그인 없이 보여 준다`() {
        val response = get(managementPort, "/actuator/scheduledtasks")
        assertEquals(200, response.statusCode())

        val body = json(response)
        val targets = (body["fixedDelay"] + body["cron"]).map { it["runnable"]["target"].asString() }
        val expected = listOf(
            "WithdrawalTaskWorker.processNext",
            "OutboxRelayScheduler.relayPending",
            "DubbingStuckJobScheduler.checkStuckJobs",
            "RefreshTokenCleanupScheduler.deleteExpiredTokens",
            "OutboxCleanupScheduler.deleteOldPublishedMessages",
            "BacklogMetrics.sample",
        )
        for (name in expected) {
            assertTrue(targets.any { it.endsWith(name) }, "$name 이 목록에 없다: $targets")
        }
        // 주기 작업을 추가하면 spring.task.scheduling.pool.size도 함께 올린다 (application.properties)
        assertEquals(expected.size, targets.size, targets.toString())
    }

    @Test
    fun `관리 포트는 밀린 일의 지표를 큐마다 보여 준다`() {
        // 지표의 목록에 이름이 있다
        // toList: JsonNode에는 map이라는 자체 메서드가 있다. 목록으로 바꾼 뒤에 Kotlin의 map을 쓴다
        val names = json(get(managementPort, "/actuator/metrics"))["names"].toList().map { it.asString() }
        assertTrue("backlog.size" in names && "backlog.oldest.age" in names, names.toString())

        // 값은 지표 하나씩 읽는다. queue 태그에 세 큐가 모두 있다
        val response = get(managementPort, "/actuator/metrics/backlog.oldest.age")
        assertEquals(200, response.statusCode())
        val body = json(response)
        assertEquals("seconds", body["baseUnit"].asString())
        val queueTag = body["availableTags"].first { it["tag"].asString() == "queue" }
        val queues: Set<String> = queueTag["values"].toList().map { it.asString() }.toSet()
        assertEquals<Set<String>>(setOf("outbox", "dubbing-jobs", "withdrawal-tasks"), queues)

        // 공개 포트에는 없다
        assertEquals(401, get(serverPort, "/actuator/metrics/backlog.oldest.age").statusCode())
    }

    @Test
    fun `관리 포트는 지표를 Prometheus가 읽는 형식으로 내보낸다`() {
        val response = get(managementPort, "/actuator/prometheus")
        assertEquals(200, response.statusCode())

        // 경보 규칙(monitoring/prometheus/alerts.yml)이 이 이름에 기댄다. 이름이 바뀌면 경보가 조용히 꺼진다.
        // Prometheus 형식에서는 이름의 점이 밑줄이 되고, 시간을 재는 지표에는 단위(_seconds)가 붙는다.
        val lines = response.body().lines()
        for (queue in listOf("outbox", "dubbing-jobs", "withdrawal-tasks")) {
            for (metric in listOf("backlog_size", "backlog_oldest_age_seconds")) {
                assertTrue(
                    lines.any { it.startsWith("$metric{") && it.contains("queue=\"$queue\"") },
                    "$metric{queue=\"$queue\"} 줄이 없다",
                )
            }
        }

        // 주기 작업의 잠금. 경보 규칙 LockedJobNotRunning이 shedlock_lock_acquired_total과 lock_name 라벨에 기댄다.
        // 횟수를 세는 지표에는 _total이 붙는다. 태그 이름의 점(lock.name)도 밑줄이 된다.
        // 이 테스트는 주기 작업을 실행하지 않는다. 그래서 이 줄들은 지표를 미리 만들어 두었다는 뜻이기도 하다.
        for (lock in listOf("dubbing-stuck-job-check", "refresh-token-cleanup", "outbox-cleanup")) {
            for (metric in listOf("shedlock_lock_attempts_total", "shedlock_lock_acquired_total", "shedlock_lock_not_acquired_total")) {
                assertTrue(
                    lines.any { it.startsWith("$metric{") && it.contains("lock_name=\"$lock\"") },
                    "$metric{lock_name=\"$lock\"} 줄이 없다",
                )
            }
        }

        // FAILED로 끝난 더빙 작업의 수. 경보 규칙 DubbingJobsFailing이 dubbing_jobs_failed_total과 reason 라벨에 기댄다.
        // 이 테스트는 작업을 실패시키지 않는다. 그래서 이 줄들은 지표를 미리 0으로 만들어 두었다는 뜻이기도 하다.
        for (reason in listOf("deadline", "attempts", "error", "voice-deleted")) {
            assertTrue(
                lines.any { it.startsWith("dubbing_jobs_failed_total{") && it.contains("reason=\"$reason\"") },
                "dubbing_jobs_failed_total{reason=\"$reason\"} 줄이 없다",
            )
        }

        // 공개 포트에는 없다
        assertEquals(401, get(serverPort, "/actuator/prometheus").statusCode())
    }

    @Test
    fun `관리 포트에도 열지 않은 기능은 없다`() {
        val token = testMembers.newMemberToken()
        for (path in listOf("/actuator/env", "/actuator/threaddump", "/actuator/heapdump", "/actuator/loggers")) {
            // 로그인 없이 허용하는 규칙은 열어 둔 기능에만 맞는다. 열지 않은 주소는 "로그인 필수"로 간다
            assertEquals(401, get(managementPort, path).statusCode(), path)
            // 토큰이 있어도 없는 주소다
            assertEquals(404, get(managementPort, path, token).statusCode(), path)
        }
    }

    @Test
    fun `관리 포트는 공개 포트와 다르다`() {
        assertNotEquals(serverPort, managementPort)
    }

    // ===================== 시작 검사 =====================

    @Test
    fun `관리 포트가 공개 포트와 나뉘어 있지 않으면 서버를 시작할 수 없다`() {
        // 관리 포트를 정하지 않았다 = 공개 포트와 같다
        assertFailsWith<IllegalStateException> {
            ManagementPortGuard(MockEnvironment().withProperty("server.port", "8080"))
        }
        // 같은 값으로 정했다
        assertFailsWith<IllegalStateException> {
            ManagementPortGuard(
                MockEnvironment().withProperty("server.port", "8080").withProperty("management.server.port", "8080"),
            )
        }
        // 다른 값이면 만들 수 있다
        ManagementPortGuard(
            MockEnvironment().withProperty("server.port", "8080").withProperty("management.server.port", "9080"),
        )
    }

    private fun get(port: Int, path: String, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET()
        if (token != null) request.header("Authorization", "Bearer $token")
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun json(response: HttpResponse<String>): JsonNode = objectMapper.readTree(response.body())
}
