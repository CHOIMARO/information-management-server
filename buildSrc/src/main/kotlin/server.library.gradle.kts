// 라이브러리 모듈: 다른 모듈이 가져다 쓰는 코드를 담는다. 혼자 실행되지 않는다 (:core, :api, :worker).
// Spring Boot 플러그인을 적용하지 않는다. 적용하면 실행 jar를 만들려고 하기 때문이다.

plugins {
	id("server.kotlin")
	// api(...)와 implementation(...)을 구분해서 쓸 수 있게 한다.
	//   api            : 이 모듈을 쓰는 모듈의 코드에서도 보인다.
	//   implementation : 이 모듈 안에서만 보인다. 실행할 때는 함께 들어간다.
	`java-library`
}
