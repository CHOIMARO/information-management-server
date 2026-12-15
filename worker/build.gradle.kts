plugins {
	id("server.library")
}

// :worker — 백그라운드 일을 시작하는 코드. 메시지 리스너(@RabbitListener)와 주기 작업(@Scheduled).
// 일의 내용은 :core의 Service가 한다. 이 모듈은 "언제 시작하는가"만 맡는다.
// :core만 안다. :api의 코드를 쓰면 컴파일되지 않는다.

dependencies {
	implementation(project(":core"))

	// 주기 작업의 잠금 (ShedLock). 한 번만 하면 되는 주기 작업을 한 프로그램만 실행하게 한다.
	// 잠금을 쓰는 코드가 모두 이 모듈에 있다. 그래서 요청만 받는 프로그램(api-server)에는 이 라이브러리가 들어가지 않는다.
	implementation(libs.shedlock.spring)
	implementation(libs.shedlock.provider.jdbc.template)
	implementation(libs.shedlock.micrometer)
}
