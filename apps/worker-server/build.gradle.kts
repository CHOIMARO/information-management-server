plugins {
	id("server.application")
}

// :apps:worker-server — 백그라운드 일을 하는 프로그램. :core와 :worker를 담는다.
// :api를 담지 않는다. 그래서 컨트롤러, Spring Security, API 문서가 이 프로그램의 jar에 없다.
// 코드는 main 클래스 하나뿐이다.

dependencies {
	implementation(project(":core"))
	implementation(project(":worker"))

	// 웹 서버(Tomcat). 이 프로그램은 API를 받지 않지만 HTTP로 상태를 보여 준다.
	//   공개 포트(8080): /livez, /readyz (헬스 체크)
	//   관리 포트(9080): /actuator/** (상태, 주기 작업의 실행 기록, 지표)
	// Actuator가 HTTP로 응답하려면 웹 서버가 필요하다. :api가 없으므로 여기서 직접 담는다.
	implementation(libs.spring.boot.starter.web)

	testImplementation(libs.spring.boot.starter.test)
	// 테스트가 진짜 PostgreSQL 컨테이너를 띄워서 이 프로그램을 실제로 시작해 본다
	testImplementation(libs.testcontainers.postgresql)
	testImplementation(libs.kotlin.test.junit5)
	testRuntimeOnly(libs.junit.platform.launcher)
}
