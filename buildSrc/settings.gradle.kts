// buildSrc: 모듈들이 함께 쓰는 빌드 설정(컨벤션 플러그인)을 두는 곳이다.
// Gradle이 본 빌드보다 먼저 이 폴더를 빌드하고, 그 결과를 모든 모듈의 빌드 스크립트에서 쓸 수 있게 한다.

// buildSrc는 별도의 빌드라서 버전 카탈로그를 따로 알려 줘야 한다. 본 빌드와 같은 파일을 가리킨다.
dependencyResolutionManagement {
	versionCatalogs {
		create("libs") {
			from(files("../gradle/libs.versions.toml"))
		}
	}
}

rootProject.name = "buildSrc"
