package io.github.qkqnfld.information_management

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * 백그라운드 일을 하는 프로그램. :core와 :worker를 담는다.
 *
 * 이 프로그램이 하는 일은 담은 모듈이 정한다. 켜고 끄는 설정이 따로 없다.
 * - 메시지: 더빙 작업 큐를 듣고 합성한다 (DubbingJobWorker).
 * - 주기: 탈퇴 후처리, 보낼 편지함의 주기 전달, 멈춘 더빙 작업 점검, 정리 배치 2개, 밀린 일 세기.
 * :api를 담지 않았으므로 컨트롤러가 없다. 이 프로그램은 앱의 요청에 응답하지 않는다.
 *
 * 웹 서버는 뜬다. 상태를 HTTP로 보여 주기 위해서다 (공개 포트의 /livez·/readyz, 관리 포트의 /actuator).
 *
 * @EnableScheduling: @Scheduled가 붙은 메서드를 주기마다 실행한다.
 */
@SpringBootApplication
@EnableScheduling
class WorkerServerApplication

fun main(args: Array<String>) {
	runApplication<WorkerServerApplication>(*args)
}
