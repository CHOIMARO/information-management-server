package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.dubbing.application.DubbingJobWorker
import io.github.qkqnfld.information_management.dubbing.infrastructure.AudioStorage
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsClient
import io.github.qkqnfld.information_management.support.TestMembers
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 프로그램의 시간대가 달라도 시각을 바르게 다루는지 확인한다.
 *
 * api-server와 worker-server는 다른 프로그램이다. 두 프로그램의 시간대가 같다는 보장이 없다
 * (시간대는 환경변수 TZ가 정한다. 한 프로그램에서 그 값이 빠지면 UTC가 된다).
 * 시각을 순간(Instant, timestamptz)으로 저장하고 비교하면 프로그램의 시간대가 결과를 바꾸지 않는다.
 *
 * 이 테스트는 한 프로그램 안에서 기본 시간대를 바꿔서 "시간대가 다른 두 프로그램"을 흉내 낸다.
 * 기본 시간대는 JVM 전체의 값이다. 그래서 블록이 끝나면 반드시 원래 값으로 되돌린다 (inTimeZone).
 */
@SpringBootTest
@AutoConfigureMockMvc
class TimeZoneTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var testMembers: TestMembers

    @Autowired
    private lateinit var worker: DubbingJobWorker

    @Autowired
    private lateinit var dubbingJobRepository: DubbingJobRepository

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var entityManagerFactory: EntityManagerFactory

    @MockitoBean
    private lateinit var ttsClient: TtsClient

    @MockitoBean
    private lateinit var audioStorage: AudioStorage

    @MockitoBean
    private lateinit var messagePublisher: MessagePublisher

    private lateinit var token: String

    @BeforeEach
    fun setUp() {
        dubbingJobRepository.deleteAll()
        token = testMembers.newMemberToken()
        whenever(ttsClient.synthesize(any(), any(), any())).thenReturn(byteArrayOf(1, 2, 3))
        whenever(audioStorage.createDownloadUrl(any())).thenReturn("https://s3.test/presigned-url")
    }

    @Test
    fun `접수한 프로그램과 처리하는 프로그램의 시간대가 달라도 기한 안의 작업을 처리한다`() {
        // 접수한 프로그램은 UTC이고, 처리하는 프로그램은 한국 시간이다.
        // 벽시계의 숫자로 비교하면 접수 시각이 9시간 전으로 보인다. 그러면 받자마자 기한(2분)이 지난 작업이 된다.
        val jobId = inTimeZone("UTC") { createJobId() }

        inTimeZone("Asia/Seoul") { worker.onJobMessage(jobId.toString(), false) }

        mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
            .andExpect(jsonPath("$.status").value("COMPLETED"))
    }

    @Test
    fun `접수한 프로그램과 점검하는 프로그램의 시간대가 달라도 멈춘 작업을 찾는다`() {
        // 접수한 프로그램은 한국 시간이고, 점검하는 프로그램은 UTC이다.
        // 벽시계의 숫자로 비교하면 접수 시각이 9시간 뒤로 보인다. 그러면 점검이 9시간 동안 그 작업을 찾지 못한다.
        val jobId = inTimeZone("Asia/Seoul") { createJobId() }
        jdbcTemplate.update("update dubbing_jobs set created_at = created_at - interval '30 seconds' where id = ?", jobId)

        inTimeZone("UTC") { worker.checkStuckJobs() }

        verify(messagePublisher).publish(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())
    }

    @Test
    fun `저장한 시각은 프로그램의 시간대가 달라도 같은 순간이다`() {
        for (zone in listOf("UTC", "Asia/Seoul", "America/New_York")) {
            val before = Instant.now()
            val jobId = inTimeZone(zone) { createJobId() }
            val after = Instant.now()

            // DB가 저장한 순간을 프로그램의 시간대와 상관없는 값(1970년부터의 초)으로 읽는다
            val epochSeconds = jdbcTemplate.queryForObject(
                "select extract(epoch from created_at)::float8 from dubbing_jobs where id = ?",
                Double::class.java, jobId,
            )!!
            val stored = Instant.ofEpochMilli((epochSeconds * 1000).toLong())
            assertTrue(
                !stored.isBefore(before.minusSeconds(1)) && !stored.isAfter(after.plusSeconds(1)),
                "시간대 $zone: 저장한 순간($stored)이 요청한 순간($before ~ $after)과 다르다",
            )
        }
    }

    @Test
    fun `응답의 시각은 프로그램의 시간대가 달라도 한국 시간이다`() {
        // 앱과의 약속: 응답의 시각은 시간대 표시가 없는 한국 시간이다 (docs/app-api-guide.md)
        val body = inTimeZone("UTC") {
            val jobId = createJobId()
            mockMvc.perform(get("/dubbing-jobs/$jobId").authed())
                .andExpect(status().isOk)
                .andReturn().response.contentAsString
        }

        val createdAt = LocalDateTime.parse(Regex("\"createdAt\":\"([^\"]+)\"").find(body)!!.groupValues[1])
        val nowInKorea = LocalDateTime.now(ZoneId.of("Asia/Seoul"))
        assertTrue(
            Duration.between(createdAt, nowInKorea).abs() < Duration.ofMinutes(1),
            "응답의 createdAt($createdAt)이 지금의 한국 시간($nowInKorea)과 다르다",
        )
    }

    // ===================== 새 시각을 추가할 때의 규칙 =====================

    @Test
    fun `엔티티의 시각은 모두 순간(Instant)이다`() {
        // 벽시계의 숫자(LocalDateTime 등)를 엔티티에 두면 프로그램의 시간대가 그 값의 뜻을 정한다
        val wallClockTypes = setOf(LocalDateTime::class.java, LocalDate::class.java, java.util.Date::class.java)

        val wallClockFields = entityManagerFactory.metamodel.entities.flatMap { entity ->
            entity.attributes.filter { it.javaType in wallClockTypes }.map { "${entity.name}.${it.name}" }
        }

        assertEquals(emptyList(), wallClockFields, "엔티티의 시각은 Instant로 둔다")
    }

    @Test
    fun `시각 컬럼은 모두 순간(timestamptz)이다`() {
        // shedlock은 ShedLock이 DB의 시계(UTC)로 직접 읽고 쓴다. flyway_schema_history는 Flyway의 테이블이다.
        val wallClockColumns = jdbcTemplate.queryForList(
            """
            select table_name || '.' || column_name
            from information_schema.columns
            where table_schema = 'public'
              and data_type = 'timestamp without time zone'
              and table_name not in ('shedlock', 'flyway_schema_history')
            order by 1
            """.trimIndent(),
            String::class.java,
        )

        assertEquals(emptyList(), wallClockColumns, "시각 컬럼은 timestamptz로 만든다 (새 V파일)")
    }

    /**
     * 블록을 실행하는 동안 프로그램의 기본 시간대를 바꾼다. 끝나면 원래 값으로 되돌린다.
     * LocalDateTime.now()처럼 시간대를 받지 않는 코드는 이 값을 쓴다.
     */
    private fun <T> inTimeZone(zoneId: String, block: () -> T): T {
        val original = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
        try {
            return block()
        } finally {
            TimeZone.setDefault(original)
        }
    }

    private fun createJobId(): Long {
        val body = mockMvc.perform(
            post("/dubbing-jobs")
                .authed()
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"text":"시간대 테스트","presetVoice":"SEOHYEON"}"""),
        ).andExpect(status().isAccepted).andReturn().response.contentAsString
        return Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()
    }

    private fun org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder.authed() =
        this.header("Authorization", "Bearer $token")
}
