plugins {
	id("server.application")
}

// :apps:all-in-one — :api와 :worker를 모두 담은 서버. 한 프로세스가 요청도 받고 백그라운드 일도 한다.
// 코드는 main 클래스 하나뿐이다. 무엇을 담는지가 이 모듈의 내용이다.
// 서버를 통째로 띄우는 테스트도 여기에 둔다 (접수부터 완료까지 한 번에 확인한다).

dependencies {
	implementation(project(":core"))
	implementation(project(":api"))
	implementation(project(":worker"))

	testImplementation(libs.spring.boot.starter.test)
	// 테스트가 진짜 PostgreSQL 컨테이너를 자동으로 띄워 사용한다 (운영과 같은 DB로 테스트)
	// Testcontainers 2.x는 모듈 이름에 testcontainers- 접두사가 붙는다 (옛 이름 postgresql은 1.21.x에서 멈춤).
	// 버전은 Spring Boot가 관리하므로 적지 않는다 → 코어와 모듈이 항상 같은 버전으로 맞춰진다
	testImplementation(libs.testcontainers.postgresql)
	// 테스트가 RabbitMQ 컨테이너를 띄울 때 쓴다 (PostgreSQL과 같은 방식). 메시지를 주고받는 테스트에서 사용한다.
	testImplementation(libs.testcontainers.rabbitmq)
	testImplementation(libs.spring.boot.webmvc.test)
	// 테스트가 MockMvc로 컨트롤러를 부른다. 그래서 웹 계층(서블릿 API)이 테스트를 컴파일할 때도 보여야 한다.
	// main에서는 :api가 implementation으로 가지고 있어서 이 모듈의 코드에는 보이지 않는다.
	testImplementation(libs.spring.boot.starter.web)
	testImplementation(libs.mockito.kotlin)
	testImplementation(libs.kotlin.test.junit5)
	testRuntimeOnly(libs.junit.platform.launcher)
}
