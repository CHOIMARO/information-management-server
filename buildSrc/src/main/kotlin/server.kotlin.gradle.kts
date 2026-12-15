import org.springframework.boot.gradle.plugin.SpringBootPlugin

// 모든 모듈의 공통 설정. 모듈은 이 플러그인을 직접 쓰지 않고 server.library나 server.application을 쓴다.

plugins {
	id("org.jetbrains.kotlin.jvm")
	// Spring 어노테이션(@Component, @Transactional 등)이 붙은 클래스를 상속 가능(open)하게 만든다.
	// Kotlin 클래스는 기본이 final이고, Spring은 프록시를 만들 때 상속을 쓴다.
	id("org.jetbrains.kotlin.plugin.spring")
	// 의존성의 버전을 BOM(버전 목록)에서 가져오게 한다.
	id("io.spring.dependency-management")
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

// Spring Boot가 정한 버전 목록(BOM)을 가져온다. 그래서 Spring 계열 의존성에는 버전을 적지 않는다.
// Spring Boot 플러그인을 적용하지 않는 라이브러리 모듈도 같은 버전을 쓰게 하려고 여기서 직접 가져온다.
dependencyManagement {
	imports {
		mavenBom(SpringBootPlugin.BOM_COORDINATES)
	}
}

kotlin {
	compilerOptions {
		// -Xemit-jvm-type-annotations: List<@Size(...) String> 같은 타입 인자 위 어노테이션을
		// 바이트코드에 남긴다. 없으면 Bean Validation이 컨테이너 요소 검증을 못 본다.
		freeCompilerArgs.addAll("-Xjsr305=strict", "-Xemit-jvm-type-annotations")
	}
}

tasks.withType<Test> {
	useJUnitPlatform()
}
