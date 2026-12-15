plugins {
	kotlin("jvm") version "2.4.21"
	kotlin("plugin.spring") version "2.4.21"
	kotlin("plugin.jpa") version "2.4.21"
	id("org.springframework.boot") version "4.2.0"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "io.github.qkqnfld"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-web")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-security")
	// Actuator: 서버의 상태를 HTTP로 보여 준다. 지금은 헬스 체크(/actuator/health)만 연다.
	// 로드밸런서와 배포 스크립트가 이 주소로 "이 서버가 요청을 받을 수 있는가"를 확인한다.
	// 지표를 기록하는 라이브러리(Micrometer)도 함께 들어온다.
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	// 지표를 Prometheus가 읽는 형식으로 내보낸다 (/actuator/prometheus, 관리 포트).
	// Prometheus는 이 주소를 주기마다 읽어서 값을 시간순으로 쌓는다. 버전은 Spring Boot가 정한다.
	runtimeOnly("io.micrometer:micrometer-registry-prometheus")
	// DB 스키마 버전 관리 (마이그레이션은 src/main/resources/db/migration). H2 지원은 core에 내장.
	// Boot 4는 기술별 자동구성이 분리되어 flyway-core만으로는 동작하지 않고 이 모듈이 필요하다
	implementation("org.springframework.boot:spring-boot-flyway")
	// Flyway 10+는 DB별 지원이 모듈로 분리됨 (H2는 core 내장, PostgreSQL은 별도)
	implementation("org.flywaydb:flyway-database-postgresql")
	// Kotlin JDSL: 타입 안전 동적 쿼리 (조건 조합 검색). boot4-support가 Spring Boot 4용 실행기를 제공
	implementation("com.linecorp.kotlin-jdsl:jpql-dsl:3.8.1")
	implementation("com.linecorp.kotlin-jdsl:jpql-render:3.8.1")
	implementation("com.linecorp.kotlin-jdsl:spring-data-jpa-boot4-support:3.8.1")
	// JWT 발급/검증 라이브러리. api만 컴파일 의존, 구현체(impl)와 직렬화(jackson)는 런타임에만 필요
	implementation("io.jsonwebtoken:jjwt-api:0.13.0")
	runtimeOnly("io.jsonwebtoken:jjwt-impl:0.13.0")
	runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.13.0")
	// AWS SDK v2: 더빙 결과 mp3를 S3에 저장하고 presigned URL을 발급한다.
	// BOM(platform)이 AWS 모듈들의 버전을 하나로 맞춰 주므로 개별 모듈에는 버전을 적지 않는다.
	implementation(platform("software.amazon.awssdk:bom:2.57.8"))
	implementation("software.amazon.awssdk:s3")
	// RabbitMQ(메시지 브로커)에 접속하는 라이브러리. 메시지 큐 실습용이다 (study/rabbitmq 브랜치).
	// Boot 4.2부터 RabbitMQ용 스타터는 이 이름이다 (spring-boot-starter-amqp는 범용 AMQP 1.0용으로 바뀌었다).
	implementation("org.springframework.boot:spring-boot-starter-rabbitmq")
	// API 문서 자동 생성(OpenAPI) + Swagger UI. 3.x가 Spring Boot 4용이다 (2.x는 Boot 3용).
	// 문서 주소: /swagger-ui.html, JSON: /v3/api-docs. 운영에서는 환경변수로 끈다 (docs/ec2-setup.md 6-1).
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.0")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	// Jackson이 Kotlin 문법(생성자 기본값, null 가능성)을 이해하게 하는 모듈. Kotlin+Spring 표준 구성.
	implementation("tools.jackson.module:jackson-module-kotlin")
	runtimeOnly("org.postgresql:postgresql")
	testImplementation("org.springframework.boot:spring-boot-starter-test")
	// 테스트가 진짜 PostgreSQL 컨테이너를 자동으로 띄워 사용한다 (운영과 같은 DB로 테스트)
	// Testcontainers 2.x는 모듈 이름에 testcontainers- 접두사가 붙는다 (옛 이름 postgresql은 1.21.x에서 멈춤).
	// 버전은 Spring Boot가 관리하므로 적지 않는다 → 코어와 모듈이 항상 같은 버전으로 맞춰진다
	testImplementation("org.testcontainers:testcontainers-postgresql")
	// 테스트가 RabbitMQ 컨테이너를 띄울 때 쓴다 (PostgreSQL과 같은 방식). 메시지를 주고받는 테스트에서 사용한다.
	testImplementation("org.testcontainers:testcontainers-rabbitmq")
	testImplementation("org.springframework.boot:spring-boot-webmvc-test")
	testImplementation("org.mockito.kotlin:mockito-kotlin:6.3.0")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	compilerOptions {
		// -Xemit-jvm-type-annotations: List<@Size(...) String> 같은 타입 인자 위 어노테이션을
		// 바이트코드에 남긴다. 없으면 Bean Validation이 컨테이너 요소 검증을 못 본다.
		freeCompilerArgs.addAll("-Xjsr305=strict", "-Xemit-jvm-type-annotations")
	}
}

allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
	useJUnitPlatform()
}
