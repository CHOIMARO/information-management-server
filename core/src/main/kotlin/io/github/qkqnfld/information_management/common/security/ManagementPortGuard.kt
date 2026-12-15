package io.github.qkqnfld.information_management.common.security

import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * 관리 포트(Actuator)가 공개 포트와 나뉘어 있는지 확인한다. 나뉘어 있지 않으면 서버를 시작하지 않는다.
 *
 * 관리 포트의 운영 정보(주기 작업의 클래스 이름, 예외 내용 등)는 로그인 없이 보여 준다.
 * 그 포트를 인터넷에 열지 않는 것이 보호 장치다. 포트가 같으면 운영 정보가 공개 포트로 나간다.
 *
 * 이 확인이 :core에 있는 이유: 모든 프로그램이 Actuator를 연다.
 * 작업 프로그램(worker-server)에는 Spring Security가 없다. 그 프로그램의 공개 포트에는 로그인 검사가 없다.
 * 그래서 이 확인을 Spring Security 설정(:api의 SecurityConfig)에 두면 작업 프로그램은 확인하지 못한다.
 */
@Component
class ManagementPortGuard(environment: Environment) {

    init {
        check(ManagementPortType.get(environment) == ManagementPortType.DIFFERENT) {
            "management.server.port를 server.port와 다른 값으로 설정해야 합니다. " +
                "같은 포트에서는 Actuator의 운영 정보가 로그인 없이 공개됩니다."
        }
    }
}
