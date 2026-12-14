package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.support.TestMembers
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import kotlin.test.Test

/**
 * 헬스 체크(Actuator) 테스트.
 * 헬스 체크 주소가 로그인 없이 열리는지, 상태만 보여 주는지, 다른 Actuator 기능이 닫혀 있는지 검증한다.
 *
 * 브로커의 포트를 접속할 수 없는 값(1)으로 바꾼다. 이 테스트에서 브로커는 항상 "내려감"이다.
 * 개발자의 컴퓨터에 브로커가 떠 있어도 결과가 같다.
 */
@SpringBootTest(properties = ["spring.rabbitmq.port=1"])
@AutoConfigureMockMvc
class ActuatorHealthTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var testMembers: TestMembers

    @Test
    fun `liveness와 readiness는 로그인 없이 UP으로 응답한다`() {
        mockMvc.perform(get("/actuator/health/liveness"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("UP"))
        mockMvc.perform(get("/actuator/health/readiness"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("UP"))
    }

    @Test
    fun `브로커가 내려가면 전체 상태는 DOWN이고 readiness는 UP이다`() {
        // 전체 상태는 감시용이다. 브로커까지 본다.
        mockMvc.perform(get("/actuator/health"))
            .andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.status").value("DOWN"))
        // readiness는 로드밸런서용이다. 브로커가 없어도 서버는 요청을 받는다 (메시지는 보낼 편지함에 남는다).
        mockMvc.perform(get("/actuator/health/readiness"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("UP"))
    }

    @Test
    fun `응답에 부품별 상태는 없다`() {
        // 로그인한 사용자에게도 보여 주지 않는다 (show-details=never)
        mockMvc.perform(get("/actuator/health").header(HttpHeaders.AUTHORIZATION, "Bearer ${testMembers.newMemberToken()}"))
            .andExpect(jsonPath("$.status").exists())
            .andExpect(jsonPath("$.components").doesNotExist())
            .andExpect(jsonPath("$.details").doesNotExist())
    }

    @Test
    fun `헬스 체크는 앱용 API 문서에 들어가지 않는다`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.paths['/actuator/health']").doesNotExist())
            .andExpect(jsonPath("$.paths['/actuator/health/**']").doesNotExist())
    }

    @Test
    fun `health 밖의 Actuator 기능은 HTTP로 열려 있지 않다`() {
        val token = testMembers.newMemberToken()
        for (path in listOf("/actuator/env", "/actuator/metrics", "/actuator/scheduledtasks", "/actuator/threaddump")) {
            // 토큰이 없으면 다른 API와 같이 401이다
            mockMvc.perform(get(path)).andExpect(status().isUnauthorized)
            // 토큰이 있어도 없는 주소다
            mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer $token"))
                .andExpect(status().isNotFound)
        }
    }
}
