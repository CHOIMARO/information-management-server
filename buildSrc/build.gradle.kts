plugins {
	// src/main/kotlin의 *.gradle.kts 파일을 플러그인으로 만들어 준다 (파일 이름이 플러그인의 id가 된다).
	`kotlin-dsl`
}

repositories {
	mavenCentral()
	gradlePluginPortal()
}

// 컨벤션 플러그인이 적용하는 플러그인들. 여기에 버전이 있다.
// 그래서 각 모듈의 build.gradle.kts는 플러그인의 버전을 적지 않는다.
dependencies {
	implementation(libs.gradle.plugin.kotlin)
	implementation(libs.gradle.plugin.kotlin.allopen)
	implementation(libs.gradle.plugin.kotlin.noarg)
	implementation(libs.gradle.plugin.spring.boot)
	implementation(libs.gradle.plugin.spring.dependency.management)
}
