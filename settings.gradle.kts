plugins {
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "information-management"

// 모듈 목록. 의존 방향은 실행 모듈 → :api, :worker → :core 이다. :core는 아무도 모른다.
//
// 라이브러리 모듈 (혼자 실행되지 않는다)
//   :core   실제로 일하는 코드. 엔티티, Service, 리포지토리, 외부 연동, 공용 요소
//   :api    요청을 받는 코드. 컨트롤러, 로그인 검사, API 문서
//   :worker 백그라운드 일을 시작하는 코드. 메시지 리스너, 주기 작업
// :api와 :worker는 서로를 모른다. 서로의 코드를 쓰면 컴파일되지 않는다.
include(":core", ":api", ":worker")

// 실행 모듈 (라이브러리 모듈을 조립해서 실행 jar를 만든다). 무엇을 담았는가가 그 프로그램이 하는 일을 정한다.
//   :apps:api-server     :core + :api            요청을 받는 프로그램
//   :apps:worker-server  :core + :worker         백그라운드 일을 하는 프로그램
//   :apps:all-in-one     :core + :api + :worker  한 프로그램이 모든 일을 한다 (내 컴퓨터, 전체 흐름 테스트)
include(":apps:api-server", ":apps:worker-server", ":apps:all-in-one")
