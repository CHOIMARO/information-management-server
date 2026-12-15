plugins {
	id("server.library")
}

// :worker — 백그라운드 일을 시작하는 코드. 메시지 리스너(@RabbitListener)와 주기 작업(@Scheduled).
// 일의 내용은 :core의 Service가 한다. 이 모듈은 "언제 시작하는가"만 맡는다.
// :core만 안다. :api의 코드를 쓰면 컴파일되지 않는다.

dependencies {
	implementation(project(":core"))
}
