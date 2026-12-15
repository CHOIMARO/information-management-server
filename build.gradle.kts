// 루트 프로젝트에는 코드가 없다. 코드는 모듈에 있다 (settings.gradle.kts의 목록 참고).
//
// 빌드 설정이 있는 곳
//   gradle/libs.versions.toml  라이브러리의 좌표와 버전
//   buildSrc/                  모듈들이 함께 쓰는 설정 (Kotlin, Java 21, Spring Boot의 버전 목록)
//   <모듈>/build.gradle.kts     그 모듈의 의존성
