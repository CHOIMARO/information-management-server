plugins {
	id("server.library")
	// JPA 엔티티에 인자 없는 생성자를 만들어 준다 (JPA의 요구 사항). 엔티티는 이 모듈에만 있다.
	id("org.jetbrains.kotlin.plugin.jpa")
}

// :core — 실제로 일하는 코드. 엔티티, Service, 리포지토리, 외부 연동(Typecast, S3, SNS, RabbitMQ), 공용 요소.
// 이 모듈은 다른 모듈을 모른다. 컨트롤러의 DTO나 작업 클래스를 쓰면 컴파일되지 않는다.

dependencies {
	// ----- api: :api와 :worker의 코드도 직접 쓰는 것 -----
	// JPA와 Spring Data (리포지토리, @Transactional, Page)
	api(libs.spring.boot.starter.data.jpa)
	// RabbitMQ(메시지 브로커)에 접속하는 라이브러리.
	// Boot 4.2부터 RabbitMQ용 스타터는 이 이름이다 (spring-boot-starter-amqp는 범용 AMQP 1.0용으로 바뀌었다).
	api(libs.spring.boot.starter.rabbitmq)
	// Actuator: 서버의 상태를 HTTP로 보여 준다 (헬스 체크, 주기 작업의 실행 기록, 지표).
	// 지표를 기록하는 라이브러리(Micrometer)도 함께 들어온다.
	api(libs.spring.boot.starter.actuator)
	api(libs.kotlin.reflect)
	// Jackson이 Kotlin 문법(생성자 기본값, null 가능성)을 이해하게 하는 모듈. Kotlin+Spring 표준 구성.
	api(libs.jackson.module.kotlin)

	// ----- implementation: 이 모듈 안에서만 쓰는 것 -----
	// 외부 HTTP API를 부르는 RestClient가 들어 있다 (SNS 로그인, Typecast). 웹 서버는 들어 있지 않다.
	// api가 아니라 implementation이다. 외부 API를 부르는 일은 이 모듈의 infrastructure만 한다.
	// 그리고 @RestController도 이 라이브러리에 있다. api로 두면 :worker에서 컨트롤러를 만들 수 있게 된다.
	implementation(libs.spring.web)
	// DB 스키마 버전 관리 (마이그레이션은 src/main/resources/db/migration).
	// Boot 4는 기술별 자동구성이 분리되어 flyway-core만으로는 동작하지 않고 이 모듈이 필요하다
	implementation(libs.spring.boot.flyway)
	// Flyway 10+는 DB별 지원이 모듈로 분리됨 (H2는 core 내장, PostgreSQL은 별도)
	implementation(libs.flyway.database.postgresql)
	// Kotlin JDSL: 타입 안전 동적 쿼리 (조건 조합 검색). boot4-support가 Spring Boot 4용 실행기를 제공
	implementation(libs.kotlin.jdsl.jpql.dsl)
	implementation(libs.kotlin.jdsl.jpql.render)
	implementation(libs.kotlin.jdsl.spring.data.jpa.boot4.support)
	// JWT 발급/검증 라이브러리. api만 컴파일 의존, 구현체(impl)와 직렬화(jackson)는 런타임에만 필요
	implementation(libs.jjwt.api)
	runtimeOnly(libs.jjwt.impl)
	runtimeOnly(libs.jjwt.jackson)
	// AWS SDK v2: 더빙 결과 mp3를 S3에 저장하고 presigned URL을 발급한다.
	// BOM(platform)이 AWS 모듈들의 버전을 하나로 맞춰 주므로 개별 모듈에는 버전을 적지 않는다.
	implementation(platform(libs.aws.bom))
	implementation(libs.aws.s3)
	// 지표를 Prometheus가 읽는 형식으로 내보낸다 (/actuator/prometheus, 관리 포트).
	// Prometheus는 이 주소를 주기마다 읽어서 값을 시간순으로 쌓는다. 버전은 Spring Boot가 정한다.
	runtimeOnly(libs.micrometer.registry.prometheus)
	runtimeOnly(libs.postgresql)

	// ----- 테스트: 서버를 띄우지 않는 단위 테스트만 이 모듈에 둔다 -----
	testImplementation(libs.spring.boot.starter.test)
	testImplementation(libs.mockito.kotlin)
	testImplementation(libs.kotlin.test.junit5)
	testRuntimeOnly(libs.junit.platform.launcher)
}

// JPA 엔티티를 상속 가능(open)하게 만든다. Hibernate가 지연 로딩용 프록시를 만들 때 상속을 쓴다.
allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}
