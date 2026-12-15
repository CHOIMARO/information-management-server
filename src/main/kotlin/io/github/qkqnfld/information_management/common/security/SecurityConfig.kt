package io.github.qkqnfld.information_management.common.security

import io.github.qkqnfld.information_management.common.presentation.ErrorResponse
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import tools.jackson.databind.ObjectMapper

/**
 * Spring Security 설정.
 * 토큰 기반 무상태(stateless) API 정책: 세션을 만들지 않고,
 * 매 요청을 JwtAuthenticationFilter가 검사한 결과로만 인증을 판단한다.
 *
 * 이 규칙은 공개 포트와 관리 포트(Actuator)에 모두 적용된다.
 * 관리 포트의 운영 정보는 로그인 없이 보여 준다. 그 포트를 인터넷에 열지 않는 것이 보호 장치다.
 * 그래서 관리 포트가 공개 포트와 나뉘어 있지 않으면 서버를 시작하지 않는다.
 */
@Configuration
@EnableWebSecurity
class SecurityConfig(
    private val jwtAuthenticationFilter: JwtAuthenticationFilter,
    private val objectMapper: ObjectMapper,
    environment: Environment,
) {

    init {
        // 아래 규칙은 Actuator를 로그인 없이 연다. 관리 포트가 따로 있을 때만 안전하다.
        // 포트가 같으면 운영 정보(주기 작업의 클래스 이름, 예외 내용 등)가 공개 포트로 나간다.
        check(ManagementPortType.get(environment) == ManagementPortType.DIFFERENT) {
            "management.server.port를 server.port와 다른 값으로 설정해야 합니다. " +
                "같은 포트에서는 Actuator의 운영 정보가 로그인 없이 공개됩니다."
        }
    }

    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        return http
            // CSRF는 브라우저가 쿠키를 자동 전송하는 걸 악용하는 공격이다.
            // 토큰 방식은 쿠키를 쓰지 않으므로 공격 표면이 없어 끈다.
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                it
                    // 인증 없이 접근 가능한 문: 인증 관련 전체(/auth/**).
                    // /auth/**는 로그인 전(SNS 로그인 = 가입)이거나 access 만료 후(재발급/로그아웃)에
                    // 호출되는 API들이라 전부 열어둔다 — 각자 본문의 자격 증명이 검증 역할을 한다
                    .requestMatchers("/auth/**").permitAll()
                    // 더빙 시트의 목소리·속도 목록. 로그인 전에도 시트를 열 수 있어야 한다 (PRD D68)
                    .requestMatchers(HttpMethod.GET, "/dubbing-options").permitAll()
                    // 공개 포트의 헬스 체크. 로드밸런서와 배포 스크립트는 토큰이 없다. 응답에는 상태(UP, DOWN)만 있다.
                    .requestMatchers(HttpMethod.GET, "/livez", "/readyz").permitAll()
                    // 관리 포트의 Actuator. 관리 포트가 따로 있으면 이 규칙은 관리 포트로 온 요청에만 맞는다.
                    // 공개 포트의 /actuator/** 는 이 규칙에 맞지 않고, 아래의 "로그인 필수"로 간다.
                    .requestMatchers(EndpointRequest.toAnyEndpoint()).permitAll()
                    // (개발용) API 테스트 페이지. 로그인 전에도 열려야 하므로 GET만 허용한다
                    .requestMatchers(HttpMethod.GET, "/test.html").permitAll()
                    // (개발용) API 문서. 운영에서는 springdoc을 꺼서 이 경로들이 404가 된다
                    .requestMatchers(HttpMethod.GET, "/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                    // 그 외 전부는 로그인(유효한 토큰) 필수
                    .anyRequest().authenticated()
            }
            .exceptionHandling {
                // 필터 단계의 인증 실패는 GlobalExceptionHandler(MVC 안쪽)까지 오지 않으므로
                // 여기서 직접 같은 ErrorResponse 형식으로 응답한다.
                it.authenticationEntryPoint { _, response, _ ->
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "인증이 필요합니다")
                }
                it.accessDeniedHandler { _, response, _ ->
                    writeError(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다")
                }
            }
            // 아이디/비밀번호 폼 로그인 필터 자리에 우리 토큰 필터를 끼워 넣는다
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter::class.java)
            .build()
    }

    private fun writeError(response: HttpServletResponse, status: Int, code: String, message: String) {
        response.status = status
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = "UTF-8"
        response.writer.write(objectMapper.writeValueAsString(ErrorResponse(code = code, message = message)))
    }
}
