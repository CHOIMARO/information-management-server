# information-management-server

magic-editor 앱(Compose Multiplatform, Android·iOS)의 백엔드 서버다.
Kotlin + Spring Boot로 만들었고, 서버 구조를 배우려는 학습 프로젝트로 시작했다.

주요 기능은 SNS 로그인과 AI 더빙(텍스트를 음성으로 합성)이다.
메모 기능은 초기 학습용이며 제거할 예정이다.

## 목차

1. [주요 기능](#주요-기능)
2. [기술 스택](#기술-스택)
3. [빠른 시작](#빠른-시작)
4. [환경변수](#환경변수)
5. [API 개요](#api-개요)
6. [아키텍처](#아키텍처)
7. [핵심 설계](#핵심-설계)
8. [DB 마이그레이션](#db-마이그레이션)
9. [테스트](#테스트)
10. [CI와 배포](#ci와-배포)
11. [문서](#문서)
12. [남은 작업](#남은-작업)

## 주요 기능

### 인증

- 로그인 수단은 SNS(카카오·구글·Apple)뿐이다. 이메일 가입·로그인은 없다.
- 첫 SNS 로그인이 곧 가입이다 (find-or-create).
- 서버는 access 토큰(JWT, 1시간)과 refresh 토큰(30일)을 발급한다.
- 재발급할 때마다 refresh 토큰을 새 값으로 바꾼다 (refresh 토큰 교체).
- 교체된 refresh 토큰이 유예 시간(1분) 뒤에 다시 오면 그 로그인의 토큰을 모두 무효화한다.

### 회원

- 내 정보 조회, 프로필(이름) 수정, 탈퇴를 제공한다.
- 회원(`Member`)과 로그인 수단(`AuthCredential`)은 1:N으로 분리되어 있다.
- 같은 이메일이라도 로그인 수단이 다르면 다른 계정이다. 이메일로 계정을 자동으로 합치지 않는다.
- 탈퇴는 계정을 바로 지우고, 외부 정리(카카오 연결 끊기, Apple 토큰 취소, 데이터 삭제)는 Worker가 뒤에서 처리한다.
- 계정 연동 API(`/members/me/links/*`)는 구현되어 있지만 앱은 아직 쓰지 않는다.

### 더빙

- 텍스트(200자 이하)를 Typecast TTS로 합성해 mp3를 만든다.
- 목소리는 두 종류다.
  - AI 목소리: 서버가 정한 4종 (서현, 서연, 진우, 태우)
  - 내 목소리: 회원이 녹음 파일로 복제한 목소리 (회원당 1개, 복제 동의 필수)
- 읽기 속도는 배율(0.5~2.0)로 지정한다.
- 더빙 요청은 비동기로 처리한다. 서버는 `202`로 접수만 하고, 작업 id를 메시지 큐(RabbitMQ)로 보낸다.
- 메시지를 받은 Worker가 합성해 S3에 올린다.
- 앱은 결과 파일을 presigned URL(서명된 임시 URL, 10분)로 받는다.

### 메모 (제거 예정)

- 메모 CRUD, 키워드·태그 검색, 태그 목록을 제공한다.
- 모든 조회와 수정은 로그인 회원의 데이터로 한정한다.
- API 문서(Swagger)에서는 제외되어 있다.

## 기술 스택

| 분류 | 사용 기술 |
|---|---|
| 언어·런타임 | Kotlin 2.4, Java 21 (Gradle toolchain이 JDK를 자동으로 받는다) |
| 프레임워크 | Spring Boot 4.2 (Web MVC, Data JPA, Security, Validation) |
| DB | PostgreSQL 17, Flyway (스키마 버전 관리) |
| 조회 | Spring Data JPA, Kotlin JDSL 3.8 (조건 조합 검색) |
| 메시지 큐 | RabbitMQ 4, Spring AMQP (발행 확인·반환), 아웃박스 패턴 |
| 인증 | JJWT 0.13 (JWT 발급·검증), SNS 공개키(JWKS) 서명 검증 |
| 외부 연동 | Typecast TTS, AWS S3 (AWS SDK v2) |
| API 문서 | springdoc-openapi 3.2 (Swagger UI) |
| 상태 확인 | Spring Boot Actuator (헬스 체크, 주기 작업의 실행 기록), Micrometer (밀린 일의 지표) |
| 주기 작업 | Spring `@Scheduled`, ShedLock 7.12 (한 번만 하면 되는 작업의 잠금) |
| 감시 (로컬) | Prometheus 3 (지표 수집, 경보 규칙), Grafana 13 (그래프) |
| 테스트 | JUnit 6, Testcontainers(PostgreSQL, RabbitMQ), MockMvc, mockito-kotlin |
| 빌드·배포 | Gradle 9.7 (멀티 모듈, 버전 카탈로그, 컨벤션 플러그인), Docker, GitHub Actions, GHCR, AWS EC2·RDS·SSM |

## 빠른 시작

### 준비물

- Docker (로컬 DB, 메시지 브로커, 테스트에 필요하다)
- JDK 17 이상 (Gradle을 실행하는 데 필요하다)
- 컴파일과 실행에 쓰는 Java 21은 Gradle toolchain이 자동으로 받는다.

### 로컬에서 실행 (서버는 Gradle, DB와 브로커는 Docker)

1. PostgreSQL 컨테이너를 띄운다.

   ```bash
   docker compose up -d db
   ```

2. RabbitMQ 컨테이너를 띄운다. 더빙 작업을 처리하는 데 필요하다.

   ```bash
   docker compose up -d rabbitmq
   ```

3. 서버를 실행한다. `JWT_SECRET`은 필수다.

   ```bash
   JWT_SECRET=$(openssl rand -base64 48) ./gradlew :apps:all-in-one:bootRun
   ```

4. 공개 API로 동작을 확인한다. `200`과 목소리 목록이 오면 정상이다.

   ```bash
   curl -i http://localhost:8080/dubbing-options
   ```

5. API 문서를 연다: <http://localhost:8080/swagger-ui.html>

6. 주기 작업의 실행 기록을 본다. 관리 포트(9080)를 쓴다. [서버 상태 확인](#서버-상태-확인-앱은-쓰지-않는다)을 본다.

   ```bash
   curl http://localhost:9080/actuator/scheduledtasks
   ```

- 서버가 시작할 때 Flyway가 스키마를 자동으로 만든다.
- RabbitMQ가 없어도 서버는 시작한다. 그때 더빙 작업은 `PENDING`으로 남고, 브로커가 뜨면 처리된다.
- RabbitMQ 관리 화면은 <http://localhost:15672>다. 계정은 [compose.yaml](compose.yaml)에 있다.
- 주의: `JWT_SECRET`을 실행할 때마다 새로 만들면 이전에 발급한 토큰은 무효가 된다. 토큰을 유지하려면 같은 값을 쓴다.
- SNS 로그인과 더빙은 해당 환경변수를 넣어야 동작한다. [환경변수](#환경변수)를 본다.
- 이 명령은 한 프로그램(`all-in-one`)이 요청도 받고 백그라운드 일도 하게 띄운다.
  프로그램 둘로 띄우는 방법은 아래의 컨테이너 실행과 [아키텍처](#아키텍처)의 "프로그램"을 본다.

### 서버까지 컨테이너로 실행

```bash
JWT_SECRET=$(openssl rand -base64 48) docker compose up -d --build
```

- 이 명령은 DB, RabbitMQ, 서버를 함께 띄운다. 서버는 DB와 RabbitMQ가 접속을 받을 수 있을 때 시작한다.
- 서버는 프로그램 둘로 뜬다. `api`가 요청을 받고, `worker`가 백그라운드 일(더빙 합성, 탈퇴 후처리, 주기 작업)을 한다.
- 한쪽만 다시 만들어 띄울 수 있다. 예: `docker compose up -d --build worker`. 그동안 다른 쪽은 계속 돈다.
- `api`의 호스트 포트는 `APP_PORT`로 바꾼다 (기본 8080). 예: `APP_PORT=8082`.
- 관리 포트의 호스트 포트는 `APP_MANAGEMENT_PORT`(`api`, 기본 9080)와 `WORKER_MANAGEMENT_PORT`(`worker`, 기본 9081)로 바꾼다.
  관리 포트는 이 컴퓨터 안에서만 접속할 수 있다. `worker`는 공개 포트를 내보내지 않는다.
- 중지는 `docker compose down`이다. DB 데이터는 volume에 남는다. RabbitMQ의 큐와 메시지는 사라진다.
- DB 데이터까지 지우려면 `docker compose down -v`를 쓴다.

### 수동 테스트 도구

| 도구 | 위치 | 설명 |
|---|---|---|
| Swagger UI | `/swagger-ui.html` | Authorize 버튼에 access 토큰을 넣고 API를 호출한다 |
| HTTP 요청 모음 | [memos.http](memos.http) | IntelliJ HTTP Client용 요청 모음 |
| 테스트 페이지 | `/test.html` | 브라우저에서 API를 호출하는 개발용 페이지 |

## 환경변수

비밀 값은 모두 환경변수로 넣는다. 저장소에는 실제 값을 두지 않는다.

| 변수 | 용도 | 없을 때 |
|---|---|---|
| `JWT_SECRET` | JWT 서명 키 (32바이트 이상) | **서버가 시작하지 않는다** |
| `SPRING_DATASOURCE_URL` | DB 주소 | 로컬 compose DB(`localhost:5432`)를 쓴다 |
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | DB 계정 | 로컬 compose DB의 계정을 쓴다 |
| `SPRING_RABBITMQ_HOST`, `SPRING_RABBITMQ_PORT` | RabbitMQ 주소 | 로컬 compose 브로커(`localhost:5672`)를 쓴다 |
| `SPRING_RABBITMQ_USERNAME`, `SPRING_RABBITMQ_PASSWORD` | RabbitMQ 계정 | 로컬 compose 브로커의 계정을 쓴다 |
| `KAKAO_APP_ID` | 카카오 토큰이 우리 앱에서 발급됐는지 확인 | 카카오 로그인을 모두 거절한다 |
| `KAKAO_ADMIN_KEY` | 탈퇴할 때 카카오 연결 끊기 | 카카오 연결 끊기가 실패한다 |
| `GOOGLE_CLIENT_IDS` | 구글 idToken의 `aud` 허용 목록 (Web 클라이언트 ID) | 구글 로그인을 모두 거절한다 |
| `APPLE_CLIENT_IDS` | Apple identityToken의 `aud` 허용 목록 (번들 ID) | Apple 로그인을 모두 거절한다 |
| `APPLE_TEAM_ID`, `APPLE_KEY_ID`, `APPLE_PRIVATE_KEY` | Apple 토큰 교환·취소 | 탈퇴할 때 Apple 토큰을 취소하지 못한다 |
| `TOKEN_ENCRYPTION_KEY` | DB에 저장하는 Apple refresh 토큰의 암호화 키 (AES-256-GCM) | Apple 토큰을 저장하지 않는다 |
| `TYPECAST_API_KEY` | Typecast TTS 호출 | 더빙 작업이 실패한다 |
| `AWS_S3_BUCKET` | 더빙 결과 파일을 저장할 버킷 | 더빙 작업이 실패한다 |
| `AWS_REGION` | 버킷 리전 | `ap-northeast-2`를 쓴다 |
| `TZ` | 로그에 찍히는 시각의 시간대 (compose는 `Asia/Seoul`) | 컨테이너에서는 로그의 시각이 UTC다. 저장하는 시각과 응답의 시각은 달라지지 않는다 |
| `MANAGEMENT_SERVER_ADDRESS` | 관리 포트(9080)가 접속을 받는 주소. 컨테이너에서는 `0.0.0.0`을 넣는다 | `127.0.0.1`에서 온 접속만 받는다 |
| `SPRINGDOC_API_DOCS_ENABLED`, `SPRINGDOC_SWAGGER_UI_ENABLED` | 운영에서 `false`로 API 문서를 끈다 | API 문서가 켜진다 |

- AWS 액세스 키는 환경변수로 넣지 않는다. 로컬은 `~/.aws/credentials`를 쓰고, EC2는 IAM 역할을 쓴다.
- 주의: S3 설정을 마치기 전에는 `TYPECAST_API_KEY`를 넣지 않는다. 업로드 실패가 재시도될 때마다 Typecast 크레딧을 다시 쓴다.
- 주의: `TOKEN_ENCRYPTION_KEY`를 바꾸면 이미 저장한 Apple 토큰을 읽을 수 없다.
- 값을 넣는 방법은 [docs/s3-setup.md](docs/s3-setup.md)와 [docs/ec2-setup.md](docs/ec2-setup.md)를 본다.

## API 개요

- 공개 API는 `/auth/**`와 `GET /dubbing-options`뿐이다.
- 헬스 체크(`/livez`, `/readyz`)도 로그인 없이 열려 있다. 앱이 쓰는 API가 아니다. 아래 "서버 상태 확인"을 본다.
- 나머지 API는 `Authorization: Bearer <accessToken>` 헤더가 필요하다.
- 요청·응답 형식의 기준은 [docs/openapi.json](docs/openapi.json)이다.
- 동작 규칙(토큰 재발급, 상태 조회 간격, URL 만료)은 [docs/app-api-guide.md](docs/app-api-guide.md)에 있다.

### 인증 (공개)

| 메서드 | 경로 | 설명 |
|---|---|---|
| POST | `/auth/login/kakao` | 카카오 로그인 (카카오 access 토큰을 보낸다) |
| POST | `/auth/login/google` | 구글 로그인 (idToken을 보낸다) |
| POST | `/auth/login/apple` | Apple 로그인 (identityToken을 보낸다) |
| POST | `/auth/refresh` | access 토큰 재발급. refresh 토큰도 새 값으로 바뀐다 |
| POST | `/auth/logout` | 로그아웃. 그 로그인의 refresh 토큰을 모두 지운다 |

### 회원

| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/members/me` | 내 정보 조회 |
| PATCH | `/members/me` | 프로필(이름) 수정 |
| DELETE | `/members/me` | 회원 탈퇴 |
| POST | `/members/me/links/{kakao\|google\|apple}` | 로그인 수단 연결 |
| DELETE | `/members/me/links/{provider}` | 로그인 수단 연결 해제. `provider`는 `KAKAO`·`GOOGLE`·`APPLE`이다 (마지막 수단은 `409`) |

### 더빙

| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/dubbing-options` | 더빙 시트 선택지: AI 목소리, 속도 버튼, 글자 수 한도 (공개, 1시간 캐시) |
| GET | `/voices` | 고를 수 있는 목소리 전체 (AI 목소리 + 내 목소리) |
| POST | `/voices` | 내 목소리 등록 (`multipart/form-data`, 25MB 이하) |
| DELETE | `/voices/{id}` | 내 목소리 삭제 |
| POST | `/dubbing-jobs` | 더빙 작업 접수 (`202`, `Location` 헤더에 조회 주소) |
| GET | `/dubbing-jobs/{id}` | 더빙 작업 상태 조회. `COMPLETED`이면 `audioUrl`이 있다 |
| GET | `/dubbing-jobs` | 내 더빙 작업 목록 (페이징, 최신순) |
| DELETE | `/dubbing-jobs/{id}` | 더빙 작업과 결과 파일 삭제 |

### 메모 (제거 예정)

| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/memos` | 메모 목록 (페이징, `keyword`·`tag` 검색) |
| GET·PUT·DELETE | `/memos/{id}` | 메모 조회·수정·삭제 |
| POST | `/memos` | 메모 생성 |
| GET | `/tags` | 내 태그 목록과 태그별 메모 수 |

### 오류 응답

모든 오류는 같은 형식이다. 앱은 HTTP 상태 코드와 `code`로 분기한다.

```json
{
  "code": "INVALID_REQUEST",
  "message": "요청 값이 올바르지 않습니다",
  "fieldErrors": [
    { "field": "nickname", "reason": "닉네임은 20자 이하여야 합니다" }
  ]
}
```

- 남의 리소스에 접근하면 `403`이 아니라 `404`를 준다. 리소스의 존재를 숨기기 위해서다.

### 서버 상태 확인 (앱은 쓰지 않는다)

서버는 포트를 두 개 연다. 운영 정보에는 클래스 이름, 예외 내용 같은 서버 내부 정보가 있다. 그래서 공개 포트에 두지 않는다.

| 포트 | 있는 것 | 접속하는 쪽 |
|---|---|---|
| 8080 (공개 포트) | 앱이 쓰는 API, 헬스 체크 두 개 | 인터넷 |
| 9080 (관리 포트) | 운영 정보 (Actuator) | 서버가 도는 컴퓨터 안에서만 |

공개 포트의 헬스 체크다. 로그인이 필요 없다. 응답은 `{"status": "UP"}` 또는 `{"status": "DOWN"}`(HTTP 503)뿐이다.

| 메서드 | 경로 | 보는 것 | 쓰는 곳 |
|---|---|---|---|
| GET | `/livez` | 서버 프로세스가 살아 있는가 | 서버를 다시 시작할지 판단 |
| GET | `/readyz` | 요청을 받을 수 있는가 (시작이 끝났고 종료 중이 아니다) | 로드밸런서, 배포 스크립트 |

관리 포트의 운영 정보다. 로그인이 필요 없다. 이 포트를 인터넷에 열지 않는 것이 보호 장치다.

| 메서드 | 경로 | 보는 것 | 쓰는 곳 |
|---|---|---|---|
| GET | `/actuator/health` | DB, 브로커, 디스크까지 부품별 상태 | 감시와 경보 |
| GET | `/actuator/scheduledtasks` | 주기 작업마다 마지막 실행 시각, 성공 여부, 다음 실행 시각 | 주기 작업이 도는지 확인 |
| GET | `/actuator/metrics/{지표 이름}` | 지표 하나의 값. 이름의 목록은 `/actuator/metrics` | 일이 밀리는지 확인 (아래 "밀린 일의 지표") |
| GET | `/actuator/prometheus` | 모든 지표를 Prometheus가 읽는 형식으로 | Prometheus가 15초마다 읽는다 (아래 "지표 모으기와 경보") |

```bash
curl http://localhost:9080/actuator/scheduledtasks
curl "http://localhost:9080/actuator/metrics/backlog.oldest.age?tag=queue:outbox"
```

- 주의: 방화벽과 보안 그룹에서 관리 포트(9080)를 열지 않는다. 관리 포트는 로그인 없이 운영 정보를 보여 준다.
- 관리 포트는 기본으로 `127.0.0.1`에서 온 접속만 받는다 (`management.server.address`).
- 컨테이너로 실행하면 컨테이너 밖에서 관리 포트에 접속할 수 없다. 접속하려면 `MANAGEMENT_SERVER_ADDRESS=0.0.0.0`을 넣고,
  포트를 호스트의 `127.0.0.1`로만 내보낸다 (`-p 127.0.0.1:9080:9080`). [compose.yaml](compose.yaml)이 이렇게 한다.
- 관리 포트를 공개 포트와 같은 값으로 설정하면 서버가 시작하지 않는다. 운영 정보가 공개 포트로 나가는 것을 막는다.
- `/actuator/health`를 로드밸런서의 헬스 체크로 쓰지 않는다. 브로커가 내려가면 이 주소는 `DOWN`이 된다.
  그때도 서버는 요청을 받는다 (더빙 요청의 메시지는 보낼 편지함에 남는다).
- `/readyz`에는 DB와 브로커를 넣지 않았다. 모든 서버가 함께 쓰는 시스템이 잠깐 느려지면 모든 서버가 동시에 빠지기 때문이다.
- 프로그램 둘로 띄우면 두 프로그램이 각자 이 두 포트를 연다. `worker`의 공개 포트에는 API가 없고 헬스 체크 두 개만 있다.
  주기 작업의 실행 기록은 `worker`의 관리 포트에서 본다 (compose에서는 9081). `api`의 주기 작업은 밀린 일 세기 하나뿐이다.

주기 작업의 실행 기록을 읽을 때 알아 둘 점:

- 시각은 UTC다. 한국 시각은 9시간을 더한다.
- `SUCCESS`는 "작업이 예외를 밖으로 던지지 않았다"는 뜻이다. 보낼 편지함의 전달자(`OutboxRelay`)는 DB 장애를 직접 잡고
  다음 실행에서 다시 시도한다. 그래서 그때도 `SUCCESS`로 보인다. 밀린 일의 양은 이 기록으로 알 수 없다.
  그것은 아래의 지표로 본다.
- 기록은 마지막 실행 한 번뿐이다. 서버의 메모리에 있어서 서버를 다시 시작하면 사라진다. 서버가 여러 대면 서버마다 따로다.

#### 밀린 일의 지표

밀린 일은 접수했지만 아직 끝나지 않은 일이다. 작업이 도는지를 보지 않고 결과를 본다.
가장 오래 기다린 일의 기다린 시간이 계속 커지면 일이 밀리고 있다.

| 지표 | 뜻 |
|---|---|
| `backlog.size` | 밀린 일의 수 |
| `backlog.oldest.age` | 가장 오래 기다린 일이 기다린 시간(초). 밀린 일이 없으면 0 |

큐는 `queue` 태그로 구분한다. 주소에 `?tag=queue:이름`을 붙여서 큐 하나의 값을 읽는다.

| `queue` | 밀린 일 | 값이 계속 커지면 |
|---|---|---|
| `outbox` | 아직 브로커로 나가지 못한 메시지 | 브로커가 내려갔거나, 받을 큐가 없거나, 전달자가 멈췄다 |
| `dubbing-jobs` | 끝나지 않은 더빙 작업 (`PENDING`, `PROCESSING`) | 리스너가 메시지를 받지 못하거나, TTS 업체가 계속 실패한다 |
| `withdrawal-tasks` | 끝나지 않은 탈퇴 후처리 (`PENDING`, `PROCESSING`) | 탈퇴한 회원의 데이터가 지워지지 않고 남아 있다 |

- 서버가 15초마다 큐를 세어 둔다 (`BacklogMetrics`). 지표를 읽을 때는 DB를 읽지 않는다. 그래서 DB가 느려도 지표는 바로 읽힌다.
- 값이 `NaN`이면 "모름"이다. 0("세어 보니 밀린 일이 없다")과 다르다. 다음 경우에 `NaN`이 된다.
  - 서버를 시작한 뒤 아직 세지 않았다.
  - 세지 못했다 (예: DB 장애).
  - 마지막으로 센 뒤 1분이 지났다 (`monitoring.backlog.max-staleness-ms`). 세는 작업이 멈추거나 늦어진 경우다.
- 재시도 한도를 넘어 `FAILED`가 된 일은 세지 않는다. 그 일은 더 기다리지 않는다.
- 큐를 새로 만들면 `BacklogSource`를 구현한 빈을 하나 추가한다. 지표의 이름은 그대로다.

#### 지표 모으기와 경보 (로컬)

지표를 주소로 읽으면 지금의 값만 보인다. 그래서 값을 모으는 도구를 따로 둔다.

- **Prometheus**: 서버의 `/actuator/prometheus`를 15초마다 읽어서 값을 시간순으로 쌓는다. 쌓은 값으로 경보 규칙을 계산한다.
- **Grafana**: Prometheus에 쌓인 값을 그래프로 보여 준다. 값을 직접 저장하지 않는다.

```
[서버 :9080 /actuator/prometheus]  ←─ 15초마다 읽는다 ─  [Prometheus :9090]  ←─ 값을 묻는다 ─  [Grafana :3000]
```

1. 서버를 띄운다. 관리 포트는 기본값(9080)이어야 한다.
2. 감시 도구를 띄운다.

   ```bash
   docker compose up -d prometheus grafana
   ```

   서버를 프로그램 둘(compose의 `api`와 `worker`)로 띄웠으면 두 프로그램을 모두 읽는 설정으로 띄운다.

   ```bash
   PROMETHEUS_CONFIG=prometheus.split.yml docker compose up -d prometheus grafana
   ```

3. 화면을 연다.
   - 그래프: <http://localhost:3000> ("밀린 일" 대시보드가 첫 화면이다)
   - 경보의 상태: <http://localhost:9090/alerts>
   - Prometheus가 서버를 읽고 있는지: <http://localhost:9090/targets>
4. 끝나면 지운다. 모은 값도 함께 사라진다.

   ```bash
   docker compose rm -sf prometheus grafana
   ```

경보 규칙은 [monitoring/prometheus/alerts.yml](monitoring/prometheus/alerts.yml)에 있다.

| 경보 | 조건 | 뜻 |
|---|---|---|
| `ServerDown` | 서버의 지표를 1분 넘게 읽지 못했다 | 서버가 내려갔거나 관리 포트에 닿지 않는다 |
| `BacklogStalled` | 가장 오래 기다린 일이 10분을 넘겼고, 그 상태가 1분 이어졌다 | 그 큐의 일이 밀리고 있다 |
| `BacklogUnknown` | 밀린 일의 값이 2분 넘게 `NaN`이다 | 서버가 그 큐를 세지 못한다 (예: DB 장애) |
| `LockedJobNotRunning` | 5분 동안 어느 프로그램도 더빙 점검의 잠금을 잡지 못했고, 그 상태가 2분 이어졌다 | 더빙 점검을 아무도 실행하지 않는다 (예: 잠금이 풀리지 않는다) |
| `DubbingJobsFailing` | 최근 5분 동안 `FAILED`가 된 더빙 작업이 있다 | 작업이 실패로 끝나고 있다. 이유는 `reason` 라벨에 있다 |

- 경보는 조건에 맞으면 먼저 대기(pending)가 되고, 정해진 시간이 이어지면 울림(firing)이 된다. 잠깐 튄 값을 거르기 위해서다.
- `BacklogStalled` 하나가 모든 큐를 본다. 큐마다 기준이 달라야 하면 `queue="..."` 조건을 붙인 규칙을 추가한다.
- `DubbingJobsFailing`은 밀린 일의 지표가 보지 못하는 경우를 잡는다. 멈춘 더빙 작업은 기한(2분)이 지나면 `FAILED`가 되고, 밀린 일의 지표는 `FAILED`를 세지 않는다.
  지표는 `dubbing_jobs_failed_total`이고 `reason` 라벨이 끝난 이유다: `deadline`(기한 초과), `attempts`(재시도 한도), `error`(다시 시도해도 소용없는 오류), `voice-deleted`(사용자가 목소리를 지움. 이 경보에서 뺀다).
  한 건이라도 있으면 5분 동안 울리고 스스로 꺼진다.
- `LockedJobNotRunning`은 30초마다 도는 더빙 점검만 본다. 하루에 한 번 도는 정리 작업에는 이 규칙이 없다.
  25시간을 봐야 하는데, 시작한 지 25시간이 안 된 프로그램은 잡은 횟수가 늘지 않아서 잘못 울린다.
  지표는 [주기 작업: 종류마다 다른 장치](#주기-작업-종류마다-다른-장치)에 있다.
- 경보 규칙을 고치면 규칙 테스트를 돌린다. 가짜 값으로 "이 시각에 이 경보가 울리는가"를 확인한다.

  ```bash
  docker run --rm -v "$PWD/monitoring/prometheus:/etc/prometheus:ro" --entrypoint promtool prom/prometheus:v3 test rules /etc/prometheus/alerts.test.yml
  ```

- 대시보드는 [monitoring/grafana/dashboards/backlog.json](monitoring/grafana/dashboards/backlog.json)이 기준이다. Grafana가 30초마다 파일을 다시 읽는다.

한계와 주의:

- 알림을 보내지 않는다. 경보의 상태만 화면에 보인다. 알림을 보내려면 Alertmanager를 추가하고 받을 사람을 정해야 한다.
- 모은 값은 컨테이너를 지우면 사라진다. volume을 두지 않았다.
- 두 화면 모두 로그인이 없다. 그래서 포트를 이 컴퓨터(`127.0.0.1`)에만 연다. 밖으로 열지 않는다.
- Grafana는 보기만 할 수 있다. 쿼리를 시험할 때는 Prometheus의 화면(<http://localhost:9090>)을 쓴다.
- Prometheus는 `host.docker.internal:9080`으로 서버를 읽는다. Docker Desktop에서 동작한다.
  서버의 관리 포트를 다른 값으로 띄웠으면 [prometheus.yml](monitoring/prometheus/prometheus.yml)의 대상도 바꾼다.
- 설정 파일이 둘이다. 설정 파일이 "떠 있어야 하는 서버"의 목록을 정하기 때문이다.
  [prometheus.yml](monitoring/prometheus/prometheus.yml)은 서버 하나(9080)를, [prometheus.split.yml](monitoring/prometheus/prometheus.split.yml)은 `api`(9080)와 `worker`(9081)를 읽는다.
  Prometheus는 "띄우지 않은 서버"와 "내려간 서버"를 구분하지 못한다. 목록에 있는데 읽히지 않으면 `ServerDown`이 울린다.
- 밀린 일의 지표는 두 프로그램이 모두 낸다. `worker`가 내려가면 일이 밀리는데, 그때 `worker`는 지표를 내지 못한다.
  `api`가 센 값으로 `BacklogStalled`가 울린다. 경보 규칙과 대시보드는 `max by (queue)`로 큐마다 값 하나로 줄인다.

## 아키텍처

코드를 나누는 기준은 두 가지다.

- Gradle 모듈은 "누가 일을 시작하는가"로 나눈다.
- 패키지는 기능(도메인)과 레이어로 나눈다.

### Gradle 모듈

| 모듈 | 종류 | 담는 것 |
|---|---|---|
| `:core` | 라이브러리 | 실제로 일하는 코드. 엔티티, Service, 리포지토리, 외부 연동, 공용 요소, Flyway 파일 |
| `:api` | 라이브러리 | 요청을 받는 코드. 컨트롤러와 DTO, 오류 응답, 로그인 검사(Spring Security), API 문서 |
| `:worker` | 라이브러리 | 백그라운드 일을 시작하는 코드. 메시지 리스너, 주기 작업 |
| `:apps:api-server` | 실행 | `:core` + `:api`. 요청을 받는 프로그램 |
| `:apps:worker-server` | 실행 | `:core` + `:worker`. 백그라운드 일을 하는 프로그램 |
| `:apps:all-in-one` | 실행 | `:core` + `:api` + `:worker`. 한 프로그램이 모든 일을 한다 |

```
:apps:api-server ─────▶ :api ──────┐
:apps:all-in-one ──┬──▶ :api       ├──▶ :core
                   └──▶ :worker    │
:apps:worker-server ──▶ :worker ───┘
```

- `:core`는 다른 모듈을 모른다. `:api`와 `:worker`는 서로를 모른다. 이 방향을 어기면 컴파일되지 않는다.
- `:api`와 `:worker`는 DB의 행과 브로커의 메시지로만 이어진다. 한쪽이 다른 쪽의 코드를 부르지 않는다.
- 일의 내용(트랜잭션, 상태 변경)은 `:core`의 Service에 있다. `:api`와 `:worker`는 그 Service를 부른다.
- Spring Security, Spring MVC, springdoc은 `:api`에만 있다. `:core`와 `:worker`의 코드는 그 라이브러리를 쓸 수 없다.
- 실행 모듈에는 main 클래스와 설정 파일만 있다. 프로그램이 하는 일은 담은 모듈이 정한다. 켜고 끄는 설정이 없다.
- 설정 파일은 모듈마다 하나씩 있다 (`core-defaults.properties`, `api-defaults.properties`, `worker-defaults.properties`).
  실행 모듈의 `application.properties`가 담은 모듈의 파일을 가져온다 (`spring.config.import`).
- 라이브러리의 버전은 [gradle/libs.versions.toml](gradle/libs.versions.toml)에 있다. 모듈이 함께 쓰는 빌드 설정은 [buildSrc](buildSrc)에 있다.

### 프로그램

프로그램은 실행 중인 Spring Boot 하나다. 컨테이너 하나와 같다. 띄우는 방법은 두 가지다.

| 프로그램 | 받는 요청 | 메시지 리스너 | 주기 작업 | 쓰는 곳 |
|---|---|---|---|---|
| `api-server` | 앱의 API | 없음 | 1개 (밀린 일 세기) | 따로 띄울 때 |
| `worker-server` | 없음 (헬스 체크만) | 더빙 작업 큐 | 6개 (탈퇴 후처리, 주기 전달, 더빙 점검, 정리 배치 2개, 밀린 일 세기) | 따로 띄울 때 |
| `all-in-one` | 앱의 API | 더빙 작업 큐 | 6개 | 내 컴퓨터, 전체 흐름 테스트, CI의 이미지 |

```
앱 ──▶ [api-server] ──(작업 저장)──▶ DB ◀──(상태 변경)── [worker-server] ──▶ Typecast, S3
            └────────(메시지)──────▶ RabbitMQ ──(메시지)──────┘
```

- 두 프로그램은 서로를 부르지 않는다. DB의 행과 브로커의 메시지로만 이어진다. 그래서 한쪽을 다시 띄워도 다른 쪽은 계속 돈다.
- 나누면 더빙 합성이 몰려도 요청을 받는 쪽의 CPU, 메모리, DB 연결을 쓰지 않는다. 두 프로그램을 따로 배포하고 따로 늘릴 수 있다.
- `worker-server`가 내려가도 `api-server`는 요청을 받는다. 더빙 작업은 `PENDING`으로 쌓이고, `worker-server`가 뜨면 처리된다.
- 밀린 일은 두 프로그램이 모두 센다. `worker-server`가 내려간 동안에도 `api-server`가 "일이 밀리고 있다"는 지표를 낸다.
- 보낼 편지함의 커밋 직후 전달은 메시지를 저장한 프로그램이 한다. 10초 주기 전달은 `worker-server`만 한다.
  `api-server`만 떠 있으면, 커밋 직후에 보내지 못한 메시지는 `worker-server`가 뜰 때까지 남는다.
- 두 프로그램은 `:core`를 함께 담는다. 그래서 같은 환경변수가 필요하다. `worker-server`도 `JWT_SECRET`이 없으면 시작하지 않는다.
- 두 프로그램 모두 시작할 때 Flyway를 실행한다. Flyway가 DB 잠금으로 한 번에 하나만 실행되게 한다.
- `worker-server`에도 웹 서버가 뜬다. 헬스 체크와 운영 정보를 HTTP로 보여 주기 위해서다. Spring Security는 없다.
- `worker-server`를 여러 개 띄우면 주기 작업이 프로그램마다 돈다. 한 번만 하면 되는 주기 작업은 잠금으로 한 프로그램만 실행한다.
  [주기 작업: 종류마다 다른 장치](#주기-작업-종류마다-다른-장치)를 본다.
- 한 컴퓨터에서 Gradle로 두 프로그램을 띄울 때는 한쪽의 포트를 바꾼다.

  ```bash
  JWT_SECRET=<같은 값> ./gradlew :apps:api-server:bootRun
  JWT_SECRET=<같은 값> ./gradlew :apps:worker-server:bootRun --args='--server.port=8081 --management.server.port=9081'
  ```

### 패키지

기능(도메인) 단위로 최상위 패키지를 나누고, 각 도메인 안을 4개 레이어로 나눈다. 모듈이 달라도 패키지 이름은 같다.

```
io.github.qkqnfld.information_management
├── common/
│   ├── config/           # S3, JDSL 설정 (:core) · OpenAPI 설정 (:api)
│   ├── exception/        # 도메인 예외의 공통 부모 (NotFoundException 등)
│   ├── messaging/        # MessagePublisher(브로커 발행), Outbox·OutboxRelay(아웃박스 패턴)
│   ├── monitoring/       # BacklogSource(밀린 일을 세는 계약), BacklogMetrics(지표로 내보내기)
│   ├── presentation/     # ErrorResponse, PageResponse, GlobalExceptionHandler (:api)
│   └── security/         # JWT 발급, TokenCipher (:core) · SecurityConfig, JWT 필터 (:api)
├── member/               # 인증, 회원, 탈퇴
├── dubbing/              # 목소리, 더빙 작업
└── memo/                 # 메모, 태그 (제거 예정)
```

각 도메인의 레이어:

| 레이어 | 내용 | 모듈 |
|---|---|---|
| `presentation` | `~Controller`, `~Request`·`~Response` DTO | `:api` |
| `application` | `~Service`(트랜잭션 경계), 필요할 때만 `~Facade` | `:core` |
| `application` | Worker, 스케줄러 (일을 시작하는 클래스) | `:worker` |
| `domain` | `@Entity`, enum, 도메인 예외 | `:core` |
| `infrastructure` | Spring Data 리포지토리, 외부 API 클라이언트, 큐 선언(`DubbingQueueConfig`) | `:core` |

### 의존성 규칙

- 허용 방향은 `presentation → application → (domain, infrastructure)`다. 역방향은 금지한다.
- `@Entity`를 API 응답으로 직접 내보내지 않는다. Response DTO로 변환한다.
- 엔티티의 상태는 의도가 드러나는 메서드(예: `DubbingJob.complete()`)로만 바꾼다. 세터를 두지 않는다.
- 다른 도메인은 그 도메인의 Service로만 접근한다.
- 도메인 경계를 넘는 참조는 객체 연관관계가 아니라 id(`Long`)로 한다.

### Facade 규칙 (선택적 Facade)

- 기본 흐름은 Controller → Service 직행이다.
- Facade는 하나의 유스케이스가 둘 이상의 Service를 조합할 때만 만든다. Facade는 `application`에 둔다.
- Service끼리는 서로 호출하지 않는다. 조합이 필요하면 Facade로 올린다.
- 지금은 `~Facade`라는 이름의 클래스가 없다. `DubbingDataCleaner`가 두 Service(`DubbingJobService`, `VoiceService`)를 조합하는 Facade 역할을 한다.

### 도메인 간 의존 방향

- 도메인 간 의존은 한 방향으로만 둔다.
- 순환 의존이 생기면 id 참조로 낮추거나 Spring 이벤트로 방향을 끊는다.
- 지금 도메인 간 의존은 `dubbing → member`와 `memo → member`뿐이다. 두 의존 모두 `WithdrawnMemberDataCleaner` 계약 하나를 가리킨다.
- 회원 도메인은 더빙·메모 도메인을 모른다.

전체 규칙은 [CLAUDE.md](CLAUDE.md)에 있다.

## 핵심 설계

### 더빙: 메시지 큐로 처리하는 비동기 작업

TTS 합성은 수 초에서 수십 초가 걸린다. 그래서 HTTP 요청 안에서 합성하지 않는다.
서버는 작업을 저장하고, 작업 id를 RabbitMQ 큐로 보낸다. Worker는 그 메시지를 받아 작업을 처리한다.

```mermaid
sequenceDiagram
    participant App as 앱
    participant API as 서버 API
    participant DB as PostgreSQL
    participant Relay as OutboxRelay
    participant MQ as RabbitMQ
    participant Worker as DubbingJobWorker
    participant TTS as Typecast
    participant S3 as S3

    App->>API: POST /dubbing-jobs
    API->>DB: 작업(PENDING)과 메시지를 한 트랜잭션으로 저장
    API-->>App: 202 Accepted + Location
    Relay->>DB: 보낼 메시지 읽기
    Relay->>MQ: 작업 id 발행 (dubbing.jobs)
    MQ-->>Relay: 확인 응답 (ack)
    Relay->>DB: 보낸 시각 기록
    MQ->>Worker: 작업 id 전달
    Worker->>DB: 작업 행 잠금, 상태 확인 (PROCESSING)
    Worker->>TTS: 합성 요청
    TTS-->>Worker: mp3
    Worker->>S3: 업로드
    Worker->>DB: 완료 기록 (COMPLETED)
    App->>API: GET /dubbing-jobs/{id}
    API-->>App: status, audioUrl (presigned URL)
    App->>S3: 파일 다운로드
```

큐는 세 개다.

| 큐 | 역할 |
|---|---|
| `dubbing.jobs` | 처리할 작업의 id가 들어온다. Worker가 이 큐에서 메시지를 받는다 |
| `dubbing.jobs.wait` | 다시 시도할 작업의 메시지가 기다린다. 수명(TTL, 10초)이 지나면 브로커가 메시지를 `dubbing.jobs`로 옮긴다 |
| `dubbing.jobs.dlq` | 처리할 수 없는 메시지가 모인다 (DLQ, Dead Letter Queue) |

```mermaid
flowchart LR
    api["서버 API"] -->|"새 작업"| outbox["보낼 편지함"]
    worker["DubbingJobWorker"] -->|"일시적인 실패"| outbox
    outbox --> jobs["dubbing.jobs"]
    outbox --> wait["dubbing.jobs.wait"]
    wait -->|"10초 뒤"| jobs
    jobs --> worker
    jobs -->|"처리할 수 없는 메시지"| dlq["dubbing.jobs.dlq"]
```

- 기준은 DB의 상태이고 메시지는 신호다. Worker는 메시지를 받으면 작업 행을 잠그고 상태를 확인한다 (`DubbingJobService.claim`).
- 그래서 같은 메시지가 두 번 와도 작업은 한 번만 시작한다.
- 같은 작업을 두 실행이 함께 처리하는 경우는 남는다. 예: 합성하는 동안 브로커와의 연결이 끊겨서 브로커가 메시지를 다른 서버에 다시 전달했다.
  - 처리를 시작할 때마다 시도 횟수(`attempts`)가 오른다. 그 값이 그 실행의 시도 번호다.
  - 결과를 기록할 때 그 번호를 확인한다 (`DubbingJobService.complete`, `recordFailure`). 다른 실행이 이어받았으면 옛 실행의 기록을 거절한다 (펜싱 토큰).
  - 파일 키에도 시도 번호가 있다 (`dubbings/{회원 id}/{작업 id}-{시도 번호}.mp3`). 완료를 거절당한 실행은 자기 파일만 지운다. 완료된 작업의 파일은 남는다.
  - 합성은 실행마다 한다. 그래서 크레딧은 두 번 쓴다. 이것은 막지 못한다.
- Worker는 합성과 업로드를 트랜잭션 밖에서 한다. 긴 외부 호출 동안 DB 커넥션을 잡지 않기 위해서다.
- Worker는 메시지를 한 번에 1개만 받는다 (`prefetch=1`). 합성 하나가 오래 걸리기 때문이다.
- 일시적인 오류(429, 5xx, 네트워크 오류, S3 업로드 실패)는 3번까지 시도한다.
  - 서버는 작업에 다음 시도 시각(`next_attempt_at`)을 기록하고, 대기 큐로 메시지를 보낸다.
  - 다음 시도 시각 전에 온 메시지(중복)는 작업을 시작하지 못한다. 서버는 그 메시지를 대기 큐로 돌려보낸다.
- 입력 오류와 업체의 거절(인증 실패, 크레딧 부족)은 바로 `FAILED`가 된다.
- 처리할 수 없는 메시지(작업 id가 아닌 본문, 처리 중 DB 장애)는 DLQ로 간다. 같은 실패를 끝없이 반복하지 않는다.
- 멈춘 작업은 점검(30초 주기)이 찾는다. 마지막 안전망이다.
  - `PENDING`인 채 20초가 지난 작업은 메시지가 사라진 것으로 보고 메시지를 다시 보낸다. 복구는 접수 뒤 20~50초에 일어난다. 앱이 상태를 묻는 60초 안이다.
  - 20초는 메시지가 도착했어야 하는 시각부터 잰다. 새 작업은 접수 시각이고, 다시 시도하려고 기다리는 작업은 다음 시도 시각이다.
  - 큐에서 기다리는 작업에 메시지를 한 번 더 보내도 문제없다. 받는 쪽이 DB의 상태를 보고 버린다. 그래서 이 기준은 짧게 잡는다.
- 작업에는 기한이 있다 (`dubbing.worker.deadline-seconds`, 2분). 접수한 뒤 기한이 지난 작업은 새 시도를 시작하지 않고 `FAILED`로 끝낸다.
  - 메시지를 받은 쪽(`claim`)과 점검(`failExpiredJobs`)이 기한을 확인한다. 이미 시작한 시도는 끊지 않는다.
  - 기한이 없으면 작업 프로그램이 오래 내려가 있다가 뜰 때 아무도 기다리지 않는 요청을 합성한다.
  - `PROCESSING`인 채 5분이 지난 작업은 서버가 처리 중에 멈춘 것으로 본다. 그 작업은 이미 기한을 넘었으므로 점검이 `FAILED`로 끝낸다.
    서버가 죽은 경우는 브로커가 메시지를 곧바로 다시 전달하므로 5분을 기다리지 않는다.
- S3 버킷은 비공개다. 파일은 서버를 거치지 않고 앱이 S3에서 직접 받는다.
- `TtsClient` 인터페이스가 TTS 업체를 숨긴다. 업체를 바꿀 때는 구현체(`TypecastTtsClient`)만 교체한다.
- 업체가 발급한 목소리 id는 앱에 노출하지 않는다. 앱이 그 값을 직접 보낼 수 있으면 남의 목소리로 합성할 수 있기 때문이다.

### 메시지 발행: 아웃박스 패턴

DB 커밋과 브로커 발행은 한 트랜잭션으로 묶을 수 없다.
작업은 저장했는데 메시지를 보내지 못하면, 그 작업은 시작되지 않는다.
그래서 메시지를 브로커로 바로 보내지 않고 DB에 먼저 저장한다 (`common/messaging`).

1. Service가 `Outbox.add()`로 메시지를 보낼 편지함(`outbox_messages`)에 저장한다. 도메인의 변경과 같은 트랜잭션이다.
2. 전달자(`OutboxRelay`)가 커밋 직후에 그 메시지를 브로커로 보낸다.
3. 브로커가 메시지를 큐에 넣었다고 응답하면, 전달자가 보낸 시각(`published_at`)을 기록한다.
4. 10초마다 전달자가 아직 보내지 못한 메시지를 다시 보낸다. 이 주기 실행은 작업 쪽 프로그램에서만 돈다 (`OutboxRelayScheduler`).

- 전달자는 브로커의 응답을 두 가지로 확인한다.
  - 발행 확인(publisher confirms): 브로커가 메시지마다 ack 또는 nack을 보낸다. nack과 시간 초과(5초)는 실패다.
  - 반환(publisher returns): 넣을 큐가 없으면 브로커가 메시지를 돌려보낸다. 돌아온 메시지는 실패다.
- 두 설정 중 하나라도 꺼져 있으면 서버가 시작하지 않는다. 사라진 메시지가 "보냄"으로 남는 일을 막는다.
- 전달자는 메시지를 한 묶음(50개)씩 한 채널로 보내고, 결과를 메시지마다 기록한다.
- 브로커가 큐에 넣지 못한 메시지만 다음 시도를 미룬다. 간격은 10초부터 두 배씩 늘고 한도는 5분이다.
- 그동안 뒤의 메시지는 그대로 나간다. 보내지 못하는 메시지 하나가 다른 메시지를 막지 않는다.
- 브로커에 접속할 수 없을 때는 미루지 않는다. 브로커가 돌아오면 바로 보낸다.
- 전달 보장은 "최소 한 번"이다. 같은 메시지가 두 번 갈 수 있다. 받는 쪽은 DB의 상태를 확인해 한 번만 처리한다.
- 도착 순서는 보장하지 않는다. 받는 쪽은 순서에 기대지 않는다.
- 보낸 행은 보관 기간(7일)이 지나면 매일 04시 30분 배치(`OutboxCleanupScheduler` → `Outbox.deleteOldPublished()`)가 지운다.
  삭제는 조각으로 나눠서 한다 ([정리 작업: 조각으로 나눠서 지우기](#정리-작업-조각으로-나눠서-지우기)).
- `MessagePublisher` 인터페이스가 발행하는 쪽에서 브로커를 숨긴다. 구현체는 `RabbitMessagePublisher`다.

### 인증: refresh 토큰 교체와 재사용 감지

- access 토큰은 무상태 JWT다. 서버는 세션을 만들지 않고, 요청마다 토큰의 서명과 만료를 검사한다.
- 서버는 토큰의 회원이 아직 있는지도 확인한다. 탈퇴한 회원의 토큰은 남은 수명이 있어도 거절한다.
- refresh 토큰은 난수(UUID)이고, DB에는 SHA-256 해시만 저장한다. DB가 새어도 토큰을 쓸 수 없다.
- 같은 로그인에서 이어진 refresh 토큰은 `familyId`로 묶는다.
- 교체된 토큰은 1분 동안만 다시 받는다. 동시 재발급과 응답 유실에 대비한다.
- 1분이 지난 뒤 교체된 토큰이 오면 토큰 유출로 보고 묶음 전체를 지운다.
- 만료된 refresh 토큰은 매일 04시 배치(`RefreshTokenCleanupScheduler` → `AuthService.deleteExpiredRefreshTokens()`)가 정리한다.
  삭제는 조각으로 나눠서 한다 ([정리 작업: 조각으로 나눠서 지우기](#정리-작업-조각으로-나눠서-지우기)).

### SNS 토큰 검증

| SNS | 검증 방법 |
|---|---|
| 카카오 | access 토큰으로 사용자 정보를 조회하고, 토큰의 `app_id`가 `KAKAO_APP_ID`인지 확인한다 |
| 구글 | idToken의 서명을 공개키(JWKS)로 서버가 직접 검증하고, `aud`를 확인한다 |
| Apple | identityToken의 서명을 공개키(JWKS)로 서버가 직접 검증하고, `aud`를 확인한다 |

### 회원 탈퇴: 한 트랜잭션 + 후처리 큐

1. 서버는 한 트랜잭션에서 후처리 작업(`withdrawal_tasks`)을 등록하고 계정을 지운다.
2. 서버는 바로 `204`를 응답한다. 외부 호출은 이 요청 안에서 하지 않는다.
3. `WithdrawalTaskWorker`가 후처리 작업을 처리한다. 실패하면 간격을 1, 2, 4, 8분으로 늘려 10번까지 시도한다.

- 작업 등록과 계정 삭제가 한 트랜잭션이다. 둘 중 하나만 일어나지 않는다.
- 회원 도메인은 다른 도메인을 모른다. 각 도메인이 `WithdrawnMemberDataCleaner`를 구현해 자기 데이터를 지운다 (의존성 역전).
- 탈퇴 직후 남은 access 토큰은 `JwtAuthenticationFilter`가 거절한다.

### 주기 작업: 종류마다 다른 장치

`@Scheduled`는 프로그램마다 실행된다. 주기 작업을 담은 프로그램(`worker-server`, `all-in-one`)을 2개 띄우면 주기 작업도 2번 돈다.
모든 주기 작업에 같은 장치를 쓰지 않는다. 작업의 종류에 따라 맞는 장치가 다르다.

| 주기 작업 | 종류 | 장치 |
|---|---|---|
| 탈퇴 후처리 (5초), 보낼 편지함의 주기 전달 (10초) | 나눠서 하는 일 | 행을 나눠 갖는다 (`for update skip locked`). 프로그램을 늘리면 처리량이 는다 |
| 밀린 일 세기 (15초) | 프로그램마다 해야 하는 일 | 없음. 센 값이 그 프로그램의 메모리에 있다 |
| 더빙 점검 (30초), refresh 토큰 정리 (04:00), 보낼 편지함 정리 (04:30) | 한 번만 하면 되는 일 | 잠금 (ShedLock). 한 프로그램만 실행한다 |

잠금은 `shedlock` 테이블의 행이다. 잠금 하나가 행 하나다.

1. 주기가 되면 프로그램이 "잠금이 풀려 있으면 내가 잠근다"는 `UPDATE` 한 문장을 보낸다. 그 이름의 행이 아직 없으면 `INSERT`로 만든다.
2. 바뀐 행이 있으면 잠금을 잡은 것이다. 그 프로그램이 작업을 실행한다.
3. 바뀐 행이 없으면 다른 프로그램이 쥐고 있다. 그 회차를 건너뛴다. 기다렸다가 실행하지 않는다.
4. 작업이 끝나면 잠금을 푼다. 최소 시간이 남았으면 그 시간까지는 쥔다.

| 잠금 이름 | 최대 시간 | 최소 시간 |
|---|---|---|
| `dubbing-stuck-job-check` | 2분 | 25초 |
| `refresh-token-cleanup` | 1시간 | 5분 |
| `outbox-cleanup` | 1시간 | 5분 |

- 최대 시간: 실행 중에 프로그램이 멈춰도 이 시간이 지나면 잠금이 풀린다. 실제 실행 시간보다 훨씬 길게 잡는다.
- 최소 시간: 작업이 금방 끝나도 이 시간 동안은 잠금을 쥔다. 쓰임이 작업마다 다르다.
  - 정해진 시각에 도는 작업(04:00): 모든 프로그램이 같은 시각에 시작한다. 최소 시간은 프로그램 사이의 시계 차이를 덮는다.
  - 간격으로 도는 작업(30초): 프로그램마다 시작한 시각이 달라서 박자가 어긋나 있다. A는 0초, B는 7초에 돈다.
    둘은 겹치지 않으므로 잠금만으로는 둘 다 실행한다. 최소 시간을 주기보다 조금 짧게 잡아야 "주기마다 한 번"이 된다.
- 잠금의 시각은 DB의 시계(UTC)로 잡는다. 프로그램마다 시계가 조금씩 다르기 때문이다.
- 잠금은 "동시에 두 프로그램이 실행하지 않는다"만 보장한다. 그래서 잠금을 건 작업도 두 번 실행되어도 안전하게 유지한다.
- ShedLock은 스케줄러가 아니라 잠금이다. 놓친 실행을 나중에 보충하지 않는다.
  정리 중에 프로그램이 멈추면 다음 실행은 내일이다. 정리는 "기준 시각 이전을 모두 지운다"이므로 내일의 실행이 전부 처리한다.
- 건너뛴 실행도 Actuator의 실행 기록에는 `SUCCESS`로 보인다. 실제로 실행했는지는 두 가지로 본다.
  - `shedlock` 테이블: 마지막으로 잠금을 잡은 프로그램과 시각.

    ```sql
    select name, locked_by, locked_at, lock_until from shedlock;   -- 시각은 UTC다
    ```

  - 잠금의 지표: 프로그램마다 센 횟수. `lock.name` 태그로 잠금을 구분한다.

    | 지표 | 뜻 |
    |---|---|
    | `shedlock.lock.attempts` | 잠금을 시도한 횟수 |
    | `shedlock.lock.acquired` | 잠금을 잡은 횟수. 이 프로그램이 작업을 실행한 횟수다 |
    | `shedlock.lock.not.acquired` | 잡지 못한 횟수. 다른 프로그램이 쥐고 있어서 건너뛴 횟수다 |
    | `shedlock.execution.duration` | 실행에 걸린 시간 |
    | `shedlock.execution.active` | 지금 실행 중인 수 |

    ```bash
    curl "http://localhost:9080/actuator/metrics/shedlock.lock.acquired?tag=lock.name:dubbing-stuck-job-check"
    ```

    모든 프로그램의 "잡은 횟수"를 더한 값이 작업이 실제로 실행된 횟수다. 한 프로그램이 계속 잡고 나머지가 0이어도 정상이다.
    지표는 프로그램이 시작할 때 0으로 만들어 둔다. 하루에 한 번 도는 작업도 첫 실행 전부터 값이 있다.
    더빙 점검을 아무도 실행하지 않으면 경보 `LockedJobNotRunning`이 울린다 ([지표 모으기와 경보](#지표-모으기와-경보-로컬)).

- 주의: `shedlock`의 행을 손으로 지우지 않는다. ShedLock은 행이 있다는 사실을 메모리에 기억한다.
  행을 지우면 프로그램을 다시 시작할 때까지 그 잠금을 잡지 못한다. 잠금을 풀려면 `lock_until`을 과거로 바꾼다.
- 잠금의 이름은 한 번 정하면 바꾸지 않는다. 배포 도중에 옛 프로그램과 새 프로그램이 다른 이름을 쓰면 둘 다 실행한다.
- 잠금 선언(`@SchedulerLock`)은 `:worker`의 `~Scheduler` 메서드에만 붙인다. "어느 프로그램이 실행하는가"는 업무 규칙이 아니다.
  `api-server`에는 ShedLock이 들어가지 않는다.

### 정리 작업: 조각으로 나눠서 지우기

정리 작업 둘(만료된 refresh 토큰, 보낸 지 오래된 메시지)은 지울 행을 **조각**으로 나눠서 지운다.
조각은 한 번의 트랜잭션으로 지우는 행들이다 (최대 1000행, `cleanup.chunk-size`).

`delete` 한 문장으로 지우면 트랜잭션의 길이가 행의 수에 비례한다. 긴 트랜잭션은 세 가지가 나쁘다.

1. 중간에 실패하면 전부 되돌아간다. 다음 실행은 더 많은 행으로 처음부터 시작한다.
2. PostgreSQL은 열려 있는 트랜잭션이 볼 수도 있는 옛 행을 청소(vacuum)하지 못한다. 모든 테이블이 영향을 받는다.
3. 실행 시간에 한도가 없다. 주기 작업의 잠금은 "최대 시간이 실제 실행 시간보다 훨씬 길다"는 전제에 기댄다.

역할은 넷으로 나뉜다.

| 아는 것 | 자리 |
|---|---|
| 언제 시작하는가, 어느 프로그램이 하는가 | `:worker`의 `~Scheduler` |
| 무엇을 지우는가 (기준 시각, 보관 기간) | `AuthService`, `Outbox` |
| 어떻게 나누는가 (조각의 크기, 시간 한도, 트랜잭션) | `common/cleanup/ChunkedDeleter` |
| 조각 하나를 지우는 SQL | 리포지토리 (`deleteExpiredChunk`, `deletePublishedChunk`) |

`ChunkedDeleter`는 조각마다 트랜잭션을 하나 열고 닫는다. 끝나는 경우는 셋이다.

1. 조각이 한도보다 적게 지웠다. 지울 행이 더 없다.
2. 시간 한도(`cleanup.max-duration`, 10분)를 넘었다. 경고를 남기고 멈춘다. 남은 행은 다음 실행이 지운다.
3. 조각이 실패했다. 예외를 던진다. 그때까지 지운 조각은 남는다.

조각 하나를 지우는 SQL은 아래 꼴이다.

```sql
delete from refresh_tokens
where id = any(array(
    select id from refresh_tokens
    where expires_at < :cutoff
    order by expires_at
    limit :limit
    for update skip locked
))
```

- PostgreSQL의 `delete`에는 `limit`이 없다. 그래서 지울 id를 하위 쿼리로 먼저 고른다.
- `for update skip locked`: 다른 트랜잭션이 잠근 행은 기다리지 않고 건너뛴다. 정리가 요청을 기다리지 않는다. 건너뛴 행은 다음 실행이 지운다.
- `id in (하위 쿼리)`가 아니라 `id = any(array(...))`로 쓴다. `limit`을 파라미터로 받으면 `in` 꼴은 테이블 전체를 읽는 계획이 될 수 있다
  (100만 행에서 조각 하나가 0.4ms가 아니라 37ms였다).
- 조각의 조건에는 인덱스가 있어야 한다 (`V10`). 인덱스가 없으면 조각마다 테이블 전체를 읽는다. 나누지 않을 때보다 훨씬 느리다
  (100만 행에서 조각 하나가 1ms가 아니라 99ms였다).
- 기준 시각은 시작할 때 한 번만 정한다. 모든 조각이 같은 값을 쓴다.
- 트랜잭션은 `@Transactional`이 아니라 `TransactionTemplate`으로 연다. 반복문의 한 바퀴가 트랜잭션 하나여야 하기 때문이다.
  부르는 쪽에 트랜잭션이 있어도 조각은 새 트랜잭션에서 실행한다 (`REQUIRES_NEW`).

측정 (만료된 refresh 토큰, Testcontainers PostgreSQL 17, 테스트 JVM의 힙 512MB):

| | 전체 시간 | 늘어난 힙 | 가장 긴 트랜잭션 |
|---|---|---|---|
| 바꾸기 전, 10만 행 (행을 모두 읽고 하나씩 `delete`. 한 트랜잭션) | 10.2초 | 157MB | 10.1초 |
| 바꾼 뒤, 10만 행 (100조각) | 0.14초 | 6MB | 2ms 이하 |
| 바꾼 뒤, 100만 행 (1000조각) | 1.9초 | 19MB | 2ms 이하 |

- refresh 토큰의 정리는 전체 시간도 줄었다. 바꾸기 전의 방식이 행마다 `delete`를 한 번씩 보냈기 때문이다.
- 보낼 편지함의 정리는 바꾸기 전에도 `delete` 한 문장이었다. 그쪽은 전체 시간이 줄지 않는다 (100만 행 중 39만 5천 행: 0.13초 → 0.48초).
  줄어드는 것은 트랜잭션 하나의 길이다 (128ms → 19ms). 행이 늘어도 조각의 길이는 그대로다.
- "가장 긴 트랜잭션"은 20ms마다 `pg_stat_activity`를 읽어서 본 값이다.

### 시각: 순간으로 저장하고 응답에서만 한국 시간으로 바꾼다

시각을 적는 방법은 둘이다.

| 방법 | 뜻 | Kotlin | PostgreSQL |
|---|---|---|---|
| 벽시계의 숫자 | "15:40". 어느 시간대의 숫자인지는 값에 없다 | `LocalDateTime` | `timestamp` |
| 순간 | 전 세계에서 같은 한 시점 | `Instant` | `timestamptz` |

- 서버는 시각을 순간으로 저장하고 비교한다. 엔티티의 필드는 `Instant`이고 컬럼은 `timestamptz`다.
- 한국 시간으로 바꾸는 곳은 응답 DTO뿐이다 (`toKoreaTime()`). 앱과의 약속은 "시간대 표시가 없는 한국 시간"이다.
- cron 작업의 시간대는 코드에 적는다 (`@Scheduled(zone = "Asia/Seoul")`).

풀려는 문제:

- 벽시계의 숫자는 프로그램의 시간대를 따른다 (`LocalDateTime.now()`). 프로그램은 둘이다 (`api`, `worker`).
- 한 프로그램에서 환경변수 `TZ`가 빠지면, 두 프로그램이 같은 행의 시각을 9시간 다르게 본다.
- `api`가 UTC이고 `worker`가 한국 시간이면, 방금 접수한 작업이 9시간 전에 접수한 작업으로 보인다. 모든 더빙 작업이 기한을 넘겨 실패한다.
- 반대이면, 점검이 멈춘 작업을 9시간 동안 찾지 못한다.
- 순간으로 저장하면 프로그램의 시간대가 결과를 바꾸지 않는다. `TZ`는 로그에 찍히는 시각에만 쓴다.

새 시각을 추가할 때:

1. 엔티티의 필드를 `Instant`로 둔다. 지금 시각은 `Instant.now()`로 얻는다.
2. 컬럼을 `timestamp(6) with time zone`으로 만든다 (새 V 파일).
3. 응답에 넣을 때는 응답 DTO에서 `toKoreaTime()`으로 바꾼다.

- 주의: `ddl-auto=validate`는 `Instant` 필드와 `timestamp` 컬럼의 차이를 잡지 못한다. `TimeZoneTest`가 잡는다.
- `shedlock` 테이블은 예외다. ShedLock이 DB의 시계(UTC)로 직접 읽고 쓴다.
- 기존 값의 변환은 `V11`이 했다. 그 값은 한국 시간의 벽시계 숫자였다 (`using ... at time zone 'Asia/Seoul'`).
  `using`을 빼면 PostgreSQL이 접속의 시간대로 읽는다. 접속마다 결과가 달라진다.

## DB 마이그레이션

스키마는 Flyway가 관리한다. Hibernate는 엔티티와 DB가 일치하는지 검증만 한다 (`ddl-auto=validate`).

| 파일 | 내용 |
|---|---|
| `V1__init_schema.sql` | 회원, 로그인 수단, refresh 토큰, 메모, 태그 |
| `V2__create_dubbing_tables.sql` | 내 목소리(`custom_voices`), 더빙 작업(`dubbing_jobs`) |
| `V3__sns_only_login_and_withdrawal.sql` | 비밀번호 로그인 제거, 이메일 유니크 제거, 탈퇴 후처리 작업(`withdrawal_tasks`) |
| `V4__dubbing_speed_and_voices.sql` | 더빙 속도 배율 추가, 동작 확인용 AI 목소리의 작업 행 삭제 |
| `V5__refresh_token_rotation.sql` | refresh 토큰 해시 저장과 교체(`family_id`, `rotated_at`) |
| `V6__create_outbox_messages.sql` | 보낼 편지함(`outbox_messages`) |
| `V7__dubbing_job_next_attempt_at.sql` | 더빙 작업의 다음 시도 시각(`next_attempt_at`) |
| `V8__outbox_message_retry.sql` | 보낼 편지함 메시지의 실패 횟수와 다음 시도 시각(`attempts`, `next_attempt_at`) |
| `V9__create_shedlock.sql` | 주기 작업의 잠금 테이블(`shedlock`). ShedLock이 정한 형식이다 |
| `V10__cleanup_indexes.sql` | 정리 작업이 지울 행을 찾는 인덱스 (`refresh_tokens.expires_at`, `outbox_messages.published_at`) |
| `V11__timestamps_to_timestamptz.sql` | 시각 컬럼의 타입을 `timestamp`에서 `timestamptz`로 변경. 기존 값은 한국 시간으로 읽어서 순간으로 바꾼다 |

스키마를 바꾸는 절차:

1. 엔티티를 수정한다.
2. 다음 번호의 새 파일을 `core/src/main/resources/db/migration/`에 추가한다.

- 주의: 이미 적용된 V 파일은 수정하지 않는다. 체크섬이 달라져 서버가 시작하지 않는다.
- 시각 컬럼은 `timestamp(6) with time zone`으로 만든다. 엔티티의 필드는 `Instant`로 둔다 (위 "시각").

## 테스트

```bash
./gradlew test
```

- **Docker가 필요하다.** Testcontainers가 PostgreSQL 17 컨테이너를 자동으로 띄운다.
- 기능을 검증하는 서버 테스트(`@SpringBootTest`)는 `apps/all-in-one`에 있다. 서버를 띄우지 않는 단위 테스트는 `core`에 있다.
- 프로그램의 구성 테스트는 `apps/api-server`(`ApiServerTest`)와 `apps/worker-server`(`WorkerServerTest`)에 있다.
  프로그램을 실제로 띄워서 "요청을 받는 쪽에는 주기 작업과 리스너가 없다", "작업 쪽에는 API가 없다"를 확인한다.
- 브로커를 거치는 흐름은 `DubbingJobMessagingTest`가 RabbitMQ 컨테이너(Testcontainers)로 검증한다.
- 운영과 같은 DB로 테스트한다. DB 방언 차이로 생기는 오류를 미리 잡는다.
- API 테스트는 `@SpringBootTest` + MockMvc로 HTTP 요청부터 DB까지 통과시킨다.
- 외부 연동(SNS 클라이언트, `TtsClient`, `AudioStorage`, `MessagePublisher`)은 `@MockitoBean`으로 대체한다.
- 외부 API 클라이언트는 `MockRestServiceServer`로 단위 테스트한다.
- 탈퇴 Worker는 자동 실행을 막고, 테스트가 `processNext()`를 직접 호출한다.
- 밀린 일의 지표도 자동으로 세지 않게 막고, 테스트가 `BacklogMetrics.sample()`을 직접 호출한다.
- 더빙은 리스너의 자동 시작과 전달자를 끄고, 테스트가 `onJobMessage()`와 `OutboxRelay.relay()`를 직접 호출한다.
- 서비스가 보낸 메시지는 `outbox_messages`의 행으로 확인한다.
- 주기 작업은 "언제 시작하는가"(`:worker`의 `~Scheduler`)와 "무엇을 하는가"(`:core`의 Service)가 다른 클래스에 있다.
  테스트는 일의 내용을 직접 부른다. 예: `AuthService.deleteExpiredRefreshTokens()`, `Outbox.deleteOldPublished()`.
- 정리 작업의 조각 삭제는 `ChunkedDeleterTest`가 검증한다. 실제 설정의 조각은 1000행이다.
  테스트는 조각의 크기를 2로 잡은 `ChunkedDeleter`를 직접 만든다. 그래야 행 몇 개로 여러 조각을 만들 수 있다.
- 주기 작업의 잠금은 `SchedulerLockTest`가 검증한다. 이 테스트만 `~Scheduler`의 메서드를 부른다 (잠금은 메서드를 직접 불러도 걸린다).
  프로그램 둘을 띄우는 대신 같은 메서드를 두 번 부르거나 여러 스레드로 함께 부른다. 잠금 시간이 지난 상황은 `lock_until`을 과거로 바꿔서 만든다.
- 주의: `apps/all-in-one`의 테스트용 `application.properties`는 main의 `application.properties`를 대체한다.
  그래서 그 테스트는 모듈의 설정 파일(`*-defaults.properties`)도 읽지 않는다. 모듈의 설정 파일에 필수 속성을 추가하면 테스트용 파일에도 추가한다.

## CI와 배포

GitHub Actions 워크플로([.github/workflows/ci.yml](.github/workflows/ci.yml))가 처리한다.

| 트리거 | 동작 |
|---|---|
| Pull Request | 테스트와 빌드만 한다 |
| `main` push | 테스트 → Docker 이미지 빌드 → GHCR 푸시 → 개발 서버(EC2) 배포 |
| `v*` 태그 push | 테스트 → 버전 태그 이미지를 GHCR에 푸시 |

- 테스트가 실패하면 이미지를 만들지 않는다.
- 배포는 AWS SSM Run Command를 쓴다. GitHub는 EC2에 SSH로 접속하지 않는다.
- AWS 자격 증명은 OIDC로 받는다. 액세스 키를 GitHub 시크릿에 저장하지 않는다.
- 배포는 이 커밋의 이미지(`sha-<커밋>`)를 쓴다. 어떤 커밋이 떠 있는지 정확히 알 수 있다.
- 지금 EC2는 개발 서버다. 출시할 때 운영 서버로 전환한다.
- CI의 이미지는 `all-in-one`을 담는다 ([Dockerfile](Dockerfile)의 기본값). 그래서 배포는 컨테이너 하나다.
  프로그램별 이미지는 `docker build --build-arg APP=api-server .`처럼 만든다. CI는 아직 프로그램별 이미지를 만들지 않는다.

## 문서

| 문서 | 내용 |
|---|---|
| [docs/app-api-guide.md](docs/app-api-guide.md) | 앱 연동 가이드: 동작 규칙, 오류 코드, CMP 구현 메모 |
| [docs/openapi.json](docs/openapi.json) | API 형식 (서버 코드에서 자동 생성) |
| [docs/ec2-setup.md](docs/ec2-setup.md) | EC2 생성, Docker 배포, 자동 배포 설정 |
| [docs/rds-setup.md](docs/rds-setup.md) | RDS(PostgreSQL) 생성과 연결 |
| [docs/s3-setup.md](docs/s3-setup.md) | S3 버킷, IAM 정책·역할, 로컬 자격 증명 |
| [docs/dubbing-todo.md](docs/dubbing-todo.md) | 남은 작업과 발견한 문제 |
| [CLAUDE.md](CLAUDE.md) | 아키텍처 규칙과 작업 규칙 |

## 남은 작업

전체 목록은 [docs/dubbing-todo.md](docs/dubbing-todo.md)에 있다. 출시 전에 필요한 항목은 아래와 같다.

- 운영 환경 분리 (지금 EC2를 운영으로 전환, 도메인과 HTTPS 적용)
- 개발·운영 서버의 RabbitMQ 준비 (지금은 로컬 실습용 브로커만 있다)
- 회원별 하루 더빙 사용량 제한
- 웹 탈퇴 요청 페이지
- Apple 로그인의 `nonce` 필수화
- 메모 기능 제거
