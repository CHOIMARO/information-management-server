plugins {
	id("server.application")
}

// :apps:api-server — 요청을 받는 프로그램. :core와 :api를 담는다.
// :worker를 담지 않는다. 그래서 메시지 리스너와 주기 작업(탈퇴 후처리, 주기 전달, 정리 배치)은 이 프로그램에서 돌지 않는다.
// 코드는 main 클래스 하나뿐이다.

dependencies {
	implementation(project(":core"))
	implementation(project(":api"))

	testImplementation(libs.spring.boot.starter.test)
	// 테스트가 진짜 PostgreSQL 컨테이너를 띄워서 이 프로그램을 실제로 시작해 본다
	testImplementation(libs.testcontainers.postgresql)
	testImplementation(libs.kotlin.test.junit5)
	testRuntimeOnly(libs.junit.platform.launcher)
}
