package io.github.qkqnfld.information_management

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * 요청을 받는 프로그램. :core와 :api를 담는다.
 *
 * 이 프로그램이 하는 일은 담은 모듈이 정한다. 켜고 끄는 설정이 따로 없다.
 * :worker를 담지 않았으므로 메시지 리스너와 주기 작업(탈퇴 후처리, 주기 전달, 정리 배치)은 이 프로그램에서 돌지 않는다.
 * 그 일은 작업 프로그램(worker-server)이 한다. 두 프로그램은 DB의 행과 브로커의 메시지로만 이어진다.
 *
 * @EnableScheduling: @Scheduled가 붙은 메서드를 주기마다 실행한다.
 * 이 프로그램의 주기 작업은 밀린 일 세기(BacklogMetrics) 하나다.
 * 밀린 일은 이 프로그램도 센다. 작업 프로그램이 멈춰도 "일이 밀리고 있다"는 지표가 계속 나와야 하기 때문이다.
 */
@SpringBootApplication
@EnableScheduling
class ApiServerApplication

fun main(args: Array<String>) {
	runApplication<ApiServerApplication>(*args)
}
