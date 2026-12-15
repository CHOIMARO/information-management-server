plugins {
	id("server.library")
}

// :api — 요청을 받는 코드. 컨트롤러와 요청/응답 DTO, 에러 응답, 로그인 검사(Spring Security), API 문서.
// :core만 안다. :worker의 코드를 쓰면 컴파일되지 않는다.

dependencies {
	implementation(project(":core"))

	// 웹 서버(Tomcat)와 Spring MVC
	implementation(libs.spring.boot.starter.web)
	// 요청 DTO의 입력 검증 (Bean Validation, @Valid)
	implementation(libs.spring.boot.starter.validation)
	implementation(libs.spring.boot.starter.security)
	// API 문서 자동 생성(OpenAPI) + Swagger UI. 3.x가 Spring Boot 4용이다 (2.x는 Boot 3용).
	// 문서 주소: /swagger-ui.html, JSON: /v3/api-docs. 운영에서는 환경변수로 끈다 (docs/ec2-setup.md 6-1).
	implementation(libs.springdoc.openapi.starter.webmvc.ui)
}
