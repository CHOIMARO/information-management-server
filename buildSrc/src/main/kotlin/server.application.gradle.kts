// 실행 모듈: 라이브러리 모듈을 조립해서 실행 jar를 만든다 (:apps:*).
// main 클래스와 설정 파일만 가진다.

plugins {
	id("server.kotlin")
	// bootJar(실행 jar 만들기), bootRun(실행) 작업을 준다.
	id("org.springframework.boot")
}
