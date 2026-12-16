# information-management

Kotlin + Spring Boot 백엔드 학습 프로젝트. 사용자는 안드로이드 개발자이며 서버 개발을 처음 배우는 중이다.

## 이 프로젝트에서의 역할 (글로벌 CLAUDE.md보다 우선)

- '시니어 백엔드(Spring) 개발자'로서 답변한다. 안드로이드 비유는 개념 이해를 돕는 보조 수단으로만 사용한다.
- 답변은 한국어. 코드만 주지 말고 '왜' 이 방식이 아키텍처 관점에서 좋은지 설명한다.
- 사용자가 학습 중이므로, 새 개념이 등장하면 반드시 짧게라도 설명을 덧붙인다.

## 기술 스택

- Kotlin 2.4 / Spring Boot 4.2 / Java 21 toolchain (foojay resolver가 JDK 자동 프로비저닝)
- 빌드: `./gradlew build`(모든 모듈), 실행: `./gradlew :apps:all-in-one:bootRun` (한 프로그램이 모든 일을 한다. 모듈과 프로그램은 아래 "Gradle 모듈")
  (실행에는 환경변수 `JWT_SECRET`(32바이트 이상)이 필수. 기본값이 없어 빠지면 서버가 시작하지 않는다. 테스트는 test용 properties의 키를 쓴다)
- DB: PostgreSQL 17. 로컬 개발은 `docker compose up -d db`(루트 compose.yaml, localhost:5432),
  서버까지 컨테이너로 돌리려면 `docker compose up -d --build`. 서버는 프로그램 둘(api, worker)로 뜬다
  (호스트 포트: `APP_PORT` 8080, `APP_MANAGEMENT_PORT` 9080, `WORKER_MANAGEMENT_PORT` 9081. worker는 공개 포트를 내보내지 않는다).
  테스트는 Testcontainers가 PostgreSQL 컨테이너를 자동으로 띄운다(jdbc:tc: URL) — **테스트 실행에 Docker 필요**.
  클라우드 DB(RDS) 전환 가이드는 `docs/rds-setup.md`, EC2(서울) 생성·Docker 배포 가이드는 `docs/ec2-setup.md`
  (main push → CI가 테스트·이미지 빌드 후 AWS SSM Run Command로 개발 서버 컨테이너를 교체, OIDC 역할 사용, 설정은 7-1)
  (이미지는 amd64 전용 → t3 계열만, 컨테이너가 IAM 역할을 쓰려면 메타데이터 홉 제한 2).
- 스키마는 Flyway가 관리한다 (`core/src/main/resources/db/migration/V*.sql`, `ddl-auto=validate`).
  스키마 변경 = 엔티티 수정 + 다음 번호의 새 V파일 추가. 이미 적용된 V파일은 절대 수정하지 않는다
  (체크섬 불일치로 서버가 뜨지 않음). 기존 개발 DB는 baseline-version=4로 베이스라인 처리됨.
- 시각: 서버는 시각을 순간으로 저장하고 비교한다. 엔티티는 `Instant`, 컬럼은 `timestamptz`다 (V11). 지금 시각은 `Instant.now()`로 얻는다.
  `LocalDateTime.now()`를 쓰지 않는다. 그 값은 벽시계의 숫자이고 프로그램의 시간대를 따른다.
  api-server와 worker-server의 시간대가 다르면 두 프로그램이 같은 행의 시각을 9시간 다르게 본다 (기한, 점검, 재시도, 토큰 만료가 모두 틀린다).
  한국 시간으로 바꾸는 곳은 응답 DTO뿐이다 (`:api`의 `common/presentation/KoreaTime.kt`, `toKoreaTime()`).
  앱과의 약속은 "시간대 표시가 없는 한국 시간"이다 (`docs/app-api-guide.md`). 시간대는 그 파일에 적혀 있다. 프로그램의 기본 시간대를 쓰지 않는다.
  cron 작업의 시간대도 코드에 적는다 (`@Scheduled(zone = "Asia/Seoul")`). 환경변수 TZ는 로그에 찍히는 시각에만 쓴다.
  새 시각 컬럼은 `timestamp(6) with time zone`으로 만든다. `ddl-auto=validate`는 `Instant` 필드와 `timestamp` 컬럼의 차이를 잡지 못한다.
  그 차이는 `TimeZoneTest`가 잡는다 (엔티티의 필드와 DB의 컬럼을 모두 확인한다).
  그 테스트는 프로그램의 기본 시간대를 바꿔서 "두 프로그램의 시간대가 다른 상황"을 만든다.
  shedlock 테이블은 예외다 (ShedLock이 DB의 시계로 직접 쓴다. `timestamp`, UTC).
  테스트에서 시각을 옮길 때는 DB의 값에서 계산한다 (`created_at - interval '30 seconds'`). JdbcTemplate에 시각을 넘길 때는 `Timestamp.from(Instant)`를 쓴다.
- 인증: JWT access 토큰 1시간(무상태) + refresh 토큰 30일(DB에 SHA-256 해시로 저장, RefreshToken 엔티티). 설정은 `common/security/`.
  재발급 = POST /auth/refresh: refresh 토큰 교체(rotation). 새 refresh를 주고 만료를 다시 30일로 잡는다.
  같은 로그인의 토큰은 familyId로 묶고, 교체된 토큰은 1분(jwt.refresh-reuse-grace-seconds)만 다시 받는다.
  그 뒤 재사용되면 묶음 전체 삭제 + 401 (noRollbackFor로 삭제를 커밋). 로그아웃 = 묶음 삭제. permitAll: /auth/**, GET /dubbing-options, GET /livez·/readyz(헬스 체크, 아래).
  나머지는 `Authorization: Bearer <access>` 필수. JwtAuthenticationFilter는 토큰의 회원이 아직 있는지도
  확인한다(ActiveMemberChecker, 탈퇴 직후 남은 access 토큰 거절).
  만료 refresh는 매일 04시 @Scheduled 배치(RefreshTokenCleanupScheduler → AuthService.deleteExpiredRefreshTokens)가 정리한다.
  삭제는 조각으로 나눠서 한다 (아래 "정리 작업의 삭제").
- 로그인은 SNS(카카오·구글·Apple)뿐이고 이메일 가입·로그인은 없다. 첫 SNS 로그인이 곧 가입(find-or-create)이다.
  카카오: access 토큰으로 user/me 조회 + access_token_info의 app_id가 KAKAO_APP_ID인지 확인.
  구글·Apple: 공개키(JWKS, JwksKeyLocator)로 서버가 직접 서명 검증 + aud 확인.
  구글 aud = GOOGLE_CLIENT_IDS(Web 클라이언트 ID, 앱이 serverClientId로 넘김), Apple aud = APPLE_CLIENT_IDS(번들 ID).
  설정값이 비면 그 SNS 로그인은 전부 거절한다. Apple은 authorizationCode를 refresh 토큰으로 바꿔
  AuthCredential.revokeToken에 암호화(TokenCipher, TOKEN_ENCRYPTION_KEY)해 저장한다 (탈퇴 때 취소용).
  테스트는 SNS 클라이언트를 @MockitoBean으로 대체한다 (클라이언트 자체는 MockRestServiceServer로 단위 테스트).
- 계정: 회원(Member="사람")과 로그인 수단(AuthCredential="문", 1:N)이 분리되어 있다.
  같은 이메일이라도 수단이 다르면 다른 계정이다 (PRD 9.17, 이메일 유니크 아님, 이메일로 자동 통합 금지).
  연동 API(/members/me/links/*)는 있지만 PRD상 계정 합치기는 2차라 앱은 아직 쓰지 않는다.
  프로필 수정 = PATCH /members/me(이름). 탈퇴 = DELETE /members/me: 한 트랜잭션에서 계정을 지우고
  withdrawal_tasks에 후처리(카카오 연결 끊기, Apple 토큰 취소, 도메인별 데이터 정리)를 등록하면
  WithdrawalTaskWorker(@Scheduled, DB 큐, 지수 백오프 재시도)가 처리한다. 다른 도메인은
  member의 WithdrawnMemberDataCleaner를 구현해 자기 데이터를 지운다 (DubbingDataCleaner, MemoDataCleaner).
- 서버 상태 확인(Actuator): 서버는 포트를 두 개 연다. 공개 포트(8080)는 API, 관리 포트(9080, management.server.port)는 운영 정보다.
  관리 포트는 127.0.0.1에서 온 접속만 받는다 (management.server.address. 컨테이너는 MANAGEMENT_SERVER_ADDRESS=0.0.0.0 + 호스트의 127.0.0.1로만 내보내기).
  관리 포트는 로그인 없이 보여 준다 (SecurityConfig의 EndpointRequest.toAnyEndpoint()). 그 포트를 인터넷에 열지 않는 것이 보호 장치다.
  그래서 두 포트가 같으면 ManagementPortGuard(:core)가 서버 시작을 막는다. 모든 프로그램이 이 검사를 한다.
  작업 프로그램(worker-server)에는 Spring Security가 없다. 그 프로그램의 공개 포트에는 `/livez`·`/readyz`만 있다.
  관리 포트: `/actuator/health`(DB·브로커·디스크까지 부품별 상태. 감시용), `/actuator/scheduledtasks`(주기 작업의 마지막 실행 시각·성공 여부·다음 실행 시각),
  `/actuator/metrics/{이름}`(지표. 아래 "밀린 일의 지표"), `/actuator/prometheus`(모든 지표를 Prometheus 형식으로. 아래 "지표 모으기와 경보").
  공개 포트: `/livez`(프로세스가 살아 있는가), `/readyz`(요청을 받을 수 있는가. 로드밸런서·배포용). 응답은 상태만이다.
  브로커가 내려가면 `/actuator/health`는 503이다. 그래서 로드밸런서에 쓰지 않는다.
  `/readyz`에는 DB·브로커를 넣지 않는다 (모든 서버가 함께 쓰는 시스템 때문에 모든 서버가 동시에 빠지는 것을 막는다).
  실행 기록의 SUCCESS는 "예외를 밖으로 던지지 않았다"는 뜻이다 (OutboxRelay는 DB 장애를 직접 잡으므로 그때도 SUCCESS다).
  기록은 마지막 실행 한 번뿐이고 서버마다 따로이며 재시작하면 사라진다.
  관리 포트에 기능을 추가할 때는 그 기능이 무엇을 보여 주는지 먼저 확인한다 (management.endpoints.web.exposure.include).
  검증은 `ActuatorTest` (두 포트를 실제로 띄운다: RANDOM_PORT. MockMvc에는 관리 포트가 없다).
- 주기 작업의 잠금(ShedLock, `:worker`의 `common/config/SchedulerLockConfig`): 주기 작업을 담은 프로그램을 여러 개 띄우면 `@Scheduled`가 프로그램마다 돈다.
  주기 작업의 종류마다 장치가 다르다.
  나눠서 하는 일(WithdrawalTaskWorker.processNext, OutboxRelayScheduler.relayPending)은 행을 나눠 갖는다 (for update skip locked). 잠금을 걸지 않는다 (걸면 프로그램을 늘려도 처리량이 늘지 않는다).
  프로그램마다 해야 하는 일(BacklogMetrics.sample)에도 걸지 않는다 (센 값이 그 프로그램의 메모리에 있다).
  한 번만 하면 되는 일에만 `@SchedulerLock`을 붙인다: dubbing-stuck-job-check(최대 2분, 최소 25초), refresh-token-cleanup·outbox-cleanup(최대 1시간, 최소 5분).
  잠금은 shedlock 테이블의 행이다 (V9). 잡은 프로그램만 실행하고 나머지는 그 회차를 건너뛴다 (기다리지 않는다). 건너뛴 실행도 Actuator의 실행 기록에는 SUCCESS다.
  누가 실행했는지는 shedlock 테이블의 locked_by(호스트 이름), locked_at으로 본다. 그 테이블의 시각은 UTC다 (usingDbTime: DB의 시계).
  잠금의 지표(shedlock-micrometer, 태그 lock.name): shedlock.lock.attempts(시도), shedlock.lock.acquired(잡음 = 이 프로그램이 실행함),
  shedlock.lock.not.acquired(잡지 못함 = 건너뜀), shedlock.execution.duration, shedlock.execution.active. 프로그램마다 따로 센다.
  지표는 시작할 때 0으로 만들어 둔다 (SchedulerLockConfig.LOCK_NAMES). `@SchedulerLock`을 새로 붙이면 그 이름을 이 목록에도 추가한다.
  최대 시간(lockAtMostFor)은 프로그램이 멈췄을 때 잠금이 풀리는 시간이다. 실제 실행 시간보다 훨씬 길게 잡는다.
  최소 시간(lockAtLeastFor)은 작업이 금방 끝나도 잠금을 쥐는 시간이다. cron 작업은 프로그램 사이의 시계 차이를 덮으면 된다.
  간격으로 도는 작업(fixedDelay)은 프로그램마다 박자가 어긋나 있어서, 최소 시간을 주기보다 조금 짧게 잡아야 "주기마다 한 번"이 된다. 주기를 바꾸면 최소 시간도 바꾼다.
  잠금의 이름은 한 번 정하면 바꾸지 않는다. shedlock의 행을 손으로 지우지 않는다 (풀려면 lock_until을 과거로 바꾼다).
  `@SchedulerLock`은 메서드를 직접 불러도 걸린다. 그래서 `~Scheduler`의 메서드에만 붙이고, 테스트는 일의 내용을 부른다.
  잠금은 "동시에 두 프로그램이 실행하지 않는다"만 보장한다. 잠금을 건 작업도 두 번 실행되어도 안전하게 유지한다.
  ShedLock은 `:worker`만 쓴다 (api-server에는 그 라이브러리가 없다. ApiServerTest가 확인한다). 검증은 `SchedulerLockTest`(잠금을 푸는 방법: lock_until을 과거로 update).
- 정리 작업의 삭제(`common/cleanup/`, ChunkedDeleter): 정리 작업은 지울 행을 조각으로 나눠서 지운다.
  조각 = 한 번의 트랜잭션으로 지우는 행들 (cleanup.chunk-size, 1000행). refresh 토큰의 "묶음"(같은 로그인의 토큰)과 다른 말이다.
  delete 한 문장으로 지우면 트랜잭션의 길이가 행의 수에 비례한다. 조각으로 나누면 전체 시간은 줄지 않고 트랜잭션 하나의 길이가 줄어든다.
  ChunkedDeleter가 조각마다 새 트랜잭션을 연다 (TransactionTemplate, REQUIRES_NEW). 조각 하나가 실패해도 앞에서 지운 조각은 남는다.
  끝나는 경우: 조각이 한도보다 적게 지웠다, 시간 한도(cleanup.max-duration, 10분)를 넘었다(경고를 남기고 멈춘다. 남은 행은 다음 실행이 지운다), 예외.
  시간 한도는 주기 작업의 잠금의 최대 시간(1시간)보다 충분히 짧게 둔다.
  역할: 언제·어느 프로그램이 = `~Scheduler`(:worker), 무엇을 지우는가(기준 시각, 보관 기간) = Service(AuthService, Outbox),
  어떻게 나누는가 = ChunkedDeleter, 조각 하나의 SQL = 리포지토리(deleteExpiredChunk, deletePublishedChunk).
  정리하는 Service 메서드는 `@Transactional(propagation = NOT_SUPPORTED)`로 둔다 (정리가 도는 내내 열려 있는 트랜잭션을 만들지 않는다).
  기준 시각은 한 번만 정하고 모든 조각에 같은 값을 쓴다.
  조각의 SQL: `delete ... where id = any(array(select id ... where 조건 order by 정렬 limit :limit for update skip locked))`.
  PostgreSQL의 delete에는 limit이 없다. `id in (하위 쿼리)`로 쓰지 않는다 (limit을 파라미터로 받으면 테이블 전체를 읽는 계획이 될 수 있다).
  skip locked: 다른 트랜잭션이 잠근 행은 기다리지 않고 건너뛴다. 그 행은 다음 실행이 지운다.
  조각의 조건에는 인덱스가 있어야 한다 (V10: refresh_tokens.expires_at, outbox_messages.published_at). 없으면 조각마다 테이블 전체를 읽는다.
  정리에는 메서드 이름으로 만드는 삭제(deleteBy...)를 쓰지 않는다 (행을 모두 메모리로 읽은 뒤에 하나씩 지운다).
  정리 작업을 새로 만들면 인덱스(V파일) + 조각 쿼리 + ChunkedDeleter.deleteAll을 쓴다. 검증은 `ChunkedDeleterTest` (조각의 크기를 2로 잡은 ChunkedDeleter를 직접 만든다).
- 밀린 일의 지표(`common/monitoring/`): DB를 큐로 쓰는 곳마다 밀린 일(접수했지만 끝나지 않은 일)을 지표로 낸다.
  backlog.size(밀린 일의 수), backlog.oldest.age(가장 오래 기다린 일이 기다린 시간, 초). 큐는 queue 태그로 구분한다
  (outbox, dubbing-jobs, withdrawal-tasks). 작업이 도는지가 아니라 결과를 본다. 기다린 시간이 계속 커지면 일이 밀리고 있다.
  각 도메인이 BacklogSource(common의 인터페이스)를 구현해 자기 큐를 센다 (OutboxBacklog, DubbingJobBacklog, WithdrawalTaskBacklog).
  의존 방향은 도메인 → common이다. 큐를 새로 만들면 구현을 하나 추가한다. queue 이름은 한 번 정하면 바꾸지 않는다.
  BacklogMetrics가 15초마다 세어 두고(@Scheduled), 지표를 읽을 때는 메모리의 값만 읽는다 (DB가 느려도 지표는 읽힌다).
  값을 모르면 NaN이다 (0과 구분한다): 아직 세지 않았다, 세지 못했다, 센 뒤 1분이 지났다 (monitoring.backlog.max-staleness-ms).
  FAILED가 된 일은 세지 않는다. 테스트는 BacklogMetrics.sample()을 직접 부른다 (`BacklogMetricsTest`).
- 지표 모으기와 경보(로컬, `monitoring/`): `docker compose up -d prometheus grafana`로 띄우고 `docker compose rm -sf prometheus grafana`로 지운다.
  profile(monitoring)이 있어서 `docker compose up -d`에는 들어가지 않는다. 두 화면(Grafana 3000, Prometheus 9090)은 로그인이 없어서 127.0.0.1에만 연다.
  Prometheus가 15초마다 `host.docker.internal:9080/actuator/prometheus`를 읽는다 (Docker Desktop. 서버의 관리 포트가 9080이어야 한다).
  서버를 프로그램 둘(compose의 api 9080, worker 9081)로 띄웠으면 설정 파일을 바꾼다:
  `PROMETHEUS_CONFIG=prometheus.split.yml docker compose up -d prometheus grafana`. 설정 파일이 "떠 있어야 하는 서버"의 목록이다.
  목록에 있는데 읽히지 않으면 ServerDown이 울린다. 그래서 all-in-one에는 prometheus.yml(기본)을 쓴다.
  밀린 일의 지표는 두 프로그램이 모두 낸다. worker가 내려가도 api가 센 값으로 BacklogStalled가 울린다.
  경보 규칙은 `monitoring/prometheus/alerts.yml`: ServerDown(지표를 1분 넘게 읽지 못함), BacklogStalled(기다린 시간 10분 초과가 1분 이어짐. 모든 큐),
  BacklogUnknown(값이 2분 넘게 NaN), LockedJobNotRunning(더빙 점검의 잠금을 5분 동안 아무도 잡지 못한 상태가 2분 이어짐.
  하루에 한 번 도는 작업에는 이 규칙이 없다), DubbingJobsFailing(최근 5분 동안 FAILED가 된 더빙 작업이 있음. reason 라벨이 끝난 이유다.
  사용자가 목소리를 지운 경우는 뺀다. for가 없어서 한 건이라도 있으면 5분 동안 울리고 스스로 꺼진다.
  밀린 일의 지표는 FAILED를 세지 않으므로, 기한을 넘겨 FAILED가 되는 작업은 이 규칙으로만 보인다).
  알림은 보내지 않는다 (Alertmanager 없음). 규칙을 고치면 규칙 테스트를 돌린다:
  `docker run --rm -v "$PWD/monitoring/prometheus:/etc/prometheus:ro" --entrypoint promtool prom/prometheus:v3 test rules /etc/prometheus/alerts.test.yml`
  경보 규칙은 지표의 Prometheus 이름(backlog_size, backlog_oldest_age_seconds, shedlock_lock_acquired_total, dubbing_jobs_failed_total)과
  라벨(queue, lock_name, reason)에 기댄다. 그 이름은 `ActuatorTest`가 고정한다.
  Grafana(13.4)는 로그인을 꺼서 보기만 한다. 데이터 소스와 대시보드는 `monitoring/grafana/`의 파일이 기준이다 (30초마다 다시 읽는다).
  NaN은 Grafana에서 빈 값으로 온다. 대시보드는 그것을 "모름"으로 표시한다.
- 메모/태그는 소유자(Memo.memberId, id 참조) 기반: 모든 조회/수정/삭제는 로그인 회원 범위로 한정되고,
  남의 메모 접근은 404로 존재를 숨긴다 (소유권 검사는 findByIdAndMemberId 쿼리에 포함).
  통합 테스트는 @BeforeEach에서 TestMembers(apps/all-in-one/src/test …/support)로 회원을 만들고 토큰을 얻는다.
  all-in-one의 테스트용 application.properties는 main의 application.properties를 '대체'한다.
  그래서 그 테스트는 모듈의 설정 파일(`*-defaults.properties`)도 읽지 않는다 (가져오는 줄이 main의 파일에 있다).
  모듈의 설정 파일에 필수 속성을 추가하면 그 테스트용 파일에도 같이 추가해야 한다.
- 더빙(dubbing 도메인): Typecast TTS(TtsClient 인터페이스 → TypecastTtsClient)로 AI 목소리(PresetVoice, 앱 목록 순서 = 선언 순서)와
  내 목소리(CustomVoice, 회원당 1개, 복제 동의 필수, 업체 voice_id는 앱에 노출 금지)를 합성한다.
  POST /dubbing-jobs는 202로 접수만 하고, 작업과 같은 트랜잭션으로 작업 id를 보낼 편지함에 저장한다 (Outbox.add, 아래 '메시지 발행').
  커밋 뒤에 전달자(OutboxRelay)가 그 메시지를 RabbitMQ 큐(dubbing.jobs)로 보낸다.
  DubbingJobWorker의 리스너(@RabbitListener onJobMessage)가 메시지를 받아
  트랜잭션 밖에서 합성 → S3 업로드 → 조회 시 presigned URL. 기준은 DB의 상태이고 메시지는 신호다
  (DubbingJobService.claim이 행을 잠그고 상태를 확인한다). 일시적인 실패는 대기 큐(dubbing.jobs.wait, TTL)를 거쳐 다시 시도하고,
  처리할 수 없는 메시지는 DLQ(dubbing.jobs.dlq)로 간다. 재시도 메시지도 보낼 편지함을 거친다.
  다시 시도하려고 기다리는 작업에는 다음 시도 시각(DubbingJob.nextAttemptAt)을 기록한다. 그 작업의 상태는 새 작업과 같은 PENDING이다.
  그 시각 전에 온 메시지(중복)는 작업을 시작하지 않고 대기 큐로 돌려보낸다. 그래서 중복 메시지가 재시도 대기를 건너뛰지 못한다.
  테스트는 next_attempt_at을 과거로 옮겨서 대기 시간이 지난 상황을 만든다 (DubbingJobApiTest.passRetryDelay).
  멈춘 작업은 점검(DubbingJobWorker.checkStuckJobs)이 찾는다 (마지막 안전망). 점검은 30초마다 DubbingStuckJobScheduler(@Scheduled)가 시작한다.
  PENDING인 채 20초(dubbing.worker.pending-idle-seconds)가 지난 작업은 메시지를 브로커로 바로 다시 보낸다.
  20초는 "메시지가 도착했어야 하는 시각"부터 잰다. 새 작업은 접수 시각, 다시 시도하려고 기다리는 작업은 다음 시도 시각이다.
  이 기준은 짧게 잡는다 (큐에서 기다리는 작업에 한 번 더 보낸 메시지는 받는 쪽이 버린다. 앱은 60초 동안 상태를 묻는다).
  작업에는 기한이 있다 (dubbing.worker.deadline-seconds, 2분. 접수 시각부터 잰다). 기한이 지난 작업은 새 시도를 시작하지 않고 FAILED로 끝낸다.
  기한은 메시지를 받은 쪽(claim), 실패를 기록하는 쪽(recordFailure. 다음 시도 시각이 기한 뒤이면 바로 끝낸다), 점검(failExpiredJobs)이 확인한다.
  이미 시작한 시도는 끊지 않는다. PROCESSING의 기준(stale-after-minutes, 5분)은 시도 한 번의 최대 시간보다 길어야 한다 (짧으면 두 번 합성한다).
  그 기준이 기한보다 길어서, PROCESSING에 오래 남은 작업은 이어받지 않고 점검이 FAILED로 끝낸다 (서버가 죽은 경우는 브로커가 곧바로 다시 전달한다).
  같은 작업을 두 실행이 함께 처리할 수 있다 (합성하는 동안 브로커와의 연결이 끊기면 브로커가 메시지를 다른 서버에 다시 전달한다).
  처리를 시작할 때마다 시도 횟수(attempts)가 오른다. 그 값이 그 실행의 시도 번호다 (DubbingTask.attempt. 펜싱 토큰).
  결과를 기록할 때(complete, recordFailure) 그 번호를 넘긴다. 다른 실행이 작업을 이어받았으면 번호가 맞지 않아서 기록을 거절한다.
  결과를 기록하는 메서드를 추가하면 같은 확인을 넣는다 (DubbingJob.isCurrentAttempt. 행을 잠근 채로 확인한다).
  파일 키에도 시도 번호가 있다 (dubbings/{회원 id}/{작업 id}-{시도 번호}.mp3). 완료를 거절당한 실행은 자기 파일만 지운다.
  완료한 실행은 앞의 시도가 남긴 파일을 지운다. 합성은 실행마다 하므로 크레딧은 두 번 쓴다 (막지 못한다).
  작업을 FAILED로 끝내는 곳은 DubbingJobService의 fail 하나다. 끝난 이유를 지표로 센다 (dubbing.jobs.failed, reason 태그: deadline, attempts, error, voice-deleted).
  reason 값을 추가하면 DubbingJobService.FAILURE_REASONS에도 추가한다 (지표를 시작할 때 0으로 만들어 둔다).
  테스트는 created_at을 과거로 옮겨서 시간이 지난 상황을 만든다 (DubbingJobApiTest.passTimeSinceCreated).
  로컬 브로커: `docker compose up -d rabbitmq` (5672, 관리 화면 15672). 큐의 인자를 바꾸면 브로커의 기존 큐를 먼저 지운다.
  `docker compose up -d --build`는 브로커도 함께 띄운다. 서버 컨테이너(api, worker)는 서비스 이름으로 접속한다 (SPRING_RABBITMQ_HOST=rabbitmq).
  속도는 배율(speed 0.5~2.0, Typecast audio_tempo),
  글자 수는 200자. 더빙 시트 선택지(목소리·속도 버튼·글자 수)는 공개 API GET /dubbing-options가 준다.
  키는 환경변수(TYPECAST_API_KEY, AWS_S3_BUCKET),
  AWS 권한은 IAM 역할/기본 자격 증명 체인. 테스트는 TtsClient·AudioStorage·MessagePublisher를 @MockitoBean으로 대체하고
  리스너 메서드 onJobMessage()를 직접 호출한다 (리스너 자동 시작과 전달자는 테스트 설정에서 끈다).
  서비스가 보낸 메시지는 outbox_messages 행으로 확인한다.
  진짜 브로커를 거치는 흐름은 DubbingJobMessagingTest(Testcontainers RabbitMQ)가 검증한다.
  설정 가이드 `docs/s3-setup.md`, 남은 작업 `docs/dubbing-todo.md`.
- 메시지 발행(`common/messaging/`, 아웃박스 패턴): 도메인의 상태 변경과 함께 나가는 메시지는 브로커로 바로 보내지 않는다.
  Service가 Outbox.add(목적지, 본문)로 outbox_messages에 저장한다. 부르는 쪽의 트랜잭션이 필수다 (Propagation.MANDATORY).
  OutboxRelay(:core)가 MessagePublisher(인터페이스 → RabbitMessagePublisher)를 통해 보내고 published_at을 기록한다 (for update skip locked).
  보내는 계기는 둘이다: 커밋 직후(@TransactionalEventListener, 다른 스레드)와 10초 주기(OutboxRelayScheduler, :worker의 @Scheduled).
  주기 전달은 작업 쪽을 담은 프로그램에서만 돈다. api-server만 떠 있으면 커밋 직후에 보내지 못한 메시지는 worker-server가 뜰 때까지 남는다.
  RabbitMessagePublisher는 발행 확인(publisher confirms)으로 브로커의 ack를 받은 뒤에만 발행을 성공으로 본다
  (nack·시간 초과는 실패). 넣을 큐가 없어서 브로커가 돌려보낸 메시지(반환, publisher returns)도 실패로 본다.
  `spring.rabbitmq.publisher-confirm-type=correlated`와 `spring.rabbitmq.publisher-returns=true`가 필수이고,
  없으면 서버가 시작하지 않는다.
  전달자는 보낼 때가 된 메시지를 한 묶음(50개)씩 한 번에 보내고(MessagePublisher.publishAll, 한 채널), 결과를 메시지마다 기록한다.
  브로커가 큐에 넣지 못한 메시지는 다음 시도 시각(next_attempt_at)을 10초부터 두 배씩(한도 5분) 미루고 계속 다시 보낸다 (포기하지 않는다).
  그동안 뒤의 메시지는 그대로 나간다. 브로커에 접속할 수 없을 때는 미루지 않는다.
  보내지 못한 메시지는 나중에 나가므로 도착 순서는 보장하지 않는다. 받는 쪽은 순서에 기대지 않고 DB의 상태로 판단한다.
  전달 보장은 "최소 한 번"이다. 받는 쪽은 같은 메시지를 두 번 받아도 한 번만 처리해야 한다.
  보낸 행은 매일 04시 30분 @Scheduled 배치(OutboxCleanupScheduler → Outbox.deleteOldPublished)가 보관 기간(outbox.cleanup.retention-days, 7일) 뒤에 지운다.
  삭제는 조각으로 나눠서 한다 (위 "정리 작업의 삭제").
  아직 보내지 않은 행은 지우지 않는다. 테스트는 OutboxRelay.relay()를 직접 부른다 (`OutboxTest`, `OutboxCleanupTest`).

## 아키텍처: 실용형 레이어드 (선택적 Facade)

코드를 나누는 기준은 두 가지다. Gradle 모듈은 "누가 일을 시작하는가"로 나눈다. 패키지는 기능(도메인)과 레이어로 나눈다.
모듈이 달라도 패키지 이름은 같다 (예: `dubbing.application`은 `:core`에도 있고 `:worker`에도 있다).

### Gradle 모듈

| 모듈 | 담는 것 |
|---|---|
| `:core` | 실제로 일하는 코드. 엔티티, Service, 리포지토리, 외부 연동, `common`의 공용 요소, Flyway 파일 |
| `:api` | 요청을 받는 코드. `*/presentation/`(컨트롤러, DTO), `common/presentation`, SecurityConfig, JwtAuthenticationFilter, OpenApiConfig |
| `:worker` | 백그라운드 일을 시작하는 코드. DubbingJobWorker, DubbingStuckJobScheduler, WithdrawalTaskWorker, OutboxRelayScheduler, RefreshTokenCleanupScheduler, OutboxCleanupScheduler, SchedulerLockConfig(주기 작업의 잠금) |
| `:apps:api-server` | 실행 모듈. `:core` + `:api`. 요청을 받는 프로그램 |
| `:apps:worker-server` | 실행 모듈. `:core` + `:worker`. 백그라운드 일을 하는 프로그램 (웹 서버는 헬스 체크와 Actuator용으로만 뜬다) |
| `:apps:all-in-one` | 실행 모듈. `:core` + `:api` + `:worker`. 한 프로그램이 모든 일을 한다 (내 컴퓨터, 전체 흐름 테스트, CI의 이미지) |

실행 모듈에는 main 클래스와 application.properties만 있다. 프로그램이 하는 일은 담은 모듈이 정한다. 켜고 끄는 설정이 없다.

- 의존 방향: 실행 모듈 → `:api`, `:worker` → `:core`. `:core`는 다른 모듈을 모른다. `:api`와 `:worker`는 서로를 모른다.
  이 방향을 어기면 컴파일되지 않는다 (예: 컨트롤러가 작업 클래스를 쓴다, Service가 응답 DTO를 쓴다).
- 모듈은 코드를 담는 단위다. 프로그램(실행 중인 Spring Boot 하나)은 실행 모듈마다 하나다.
  api-server와 worker-server는 서로를 부르지 않는다. DB의 행과 브로커의 메시지로만 이어진다.
  둘 다 `:core`를 담으므로 같은 환경변수가 필요하다 (worker-server도 JWT_SECRET이 없으면 시작하지 않는다).
  둘 다 시작할 때 Flyway를 실행한다. Flyway가 DB 잠금으로 한 번에 하나만 실행되게 한다.
  worker-server를 여러 개 띄우면 주기 작업이 프로그램마다 돈다. 한 번만 하면 되는 주기 작업은 잠금으로 한 프로그램만 실행한다 (위 "주기 작업의 잠금").
- 새 파일의 자리: 컨트롤러·DTO·웹 설정 → `:api`. `@RabbitListener`·`@Scheduled`로 일을 시작하는 클래스 → `:worker`. 그 밖 → `:core`.
  일의 내용(트랜잭션, 상태 변경)은 `:core`의 Service에 둔다. `:api`와 `:worker`는 그 Service를 부른다.
  `~Scheduler`(`:worker`)는 "언제 시작하는가"만 안다. `@Scheduled` 메서드는 일의 내용을 부르기만 한다 (`@Transactional`을 달지 않는다).
  테스트는 `~Scheduler`가 아니라 일의 내용을 직접 부른다 (예: `AuthService.deleteExpiredRefreshTokens()`, `Outbox.deleteOldPublished()`, `DubbingJobWorker.checkStuckJobs()`).
  BacklogMetrics는 `@Scheduled`가 있지만 `:core`에 있다. 모든 프로그램이 밀린 일을 센다 (worker-server가 멈춰도 api-server가 센 값이 남는다).
  그래서 api-server의 주기 작업은 그것 하나다. `:core`에 다른 주기 작업을 두지 않는다 (ApiServerTest가 막는다).
- 라이브러리 모듈(`:core`, `:api`, `:worker`)에는 main 클래스를 두지 않는다. `@SpringBootTest`가 main 클래스를 둘 찾으면 테스트가 실패한다.
- 테스트의 자리: 기능을 검증하는 서버 테스트(`@SpringBootTest`)는 `apps/all-in-one/src/test`, 서버를 띄우지 않는 단위 테스트는 `core/src/test`.
  프로그램의 구성 테스트는 `apps/api-server`(`ApiServerTest`)와 `apps/worker-server`(`WorkerServerTest`)에 있다.
  프로그램을 실제로 띄워서 주기 작업·리스너·컨트롤러가 있는지 없는지를 확인한다.
  이 두 모듈에는 테스트용 application.properties가 없다. 실제 설정 파일을 읽고 `@SpringBootTest(properties)`로 몇 값만 바꾼다.
- 설정 파일: 모듈마다 하나씩 있다 (`core-defaults.properties`, `api-defaults.properties`, `worker-defaults.properties`. 각 모듈의 src/main/resources).
  실행 모듈의 application.properties가 담은 모듈의 파일을 `spring.config.import`로 가져온다.
  새 설정 키는 그 값을 읽는 코드가 있는 모듈의 파일에 둔다. 가져온 파일의 값이 application.properties의 값보다 우선한다.
  그래서 프로그램마다 다른 값(`spring.task.scheduling.pool.size`)은 실행 모듈의 application.properties에만 둔다.
- 빌드 설정: 라이브러리의 버전은 `gradle/libs.versions.toml`, 모듈이 함께 쓰는 설정은 `buildSrc/`(`server.library`, `server.application`),
  모듈의 의존성은 그 모듈의 `build.gradle.kts`. `:core`의 의존성은 `api(...)`로 두면 `:api`·`:worker`의 코드에도 보이고,
  `implementation(...)`으로 두면 `:core` 안에서만 보인다. Spring Security·Spring MVC·springdoc은 `:api`에만 둔다.

### 패키지

기능(도메인) 단위로 최상위 패키지를 나누고, 각 도메인 안을 4개 레이어로 나눈다.
공용 요소는 `common/`에 둔다.

```
common/
├── cleanup/          # ChunkedDeleter(많은 행을 조각으로 나눠서 지우기)
├── exception/        # NotFoundException 등 도메인 예외의 공통 부모
├── messaging/        # MessagePublisher(브로커 발행), Outbox·OutboxRelay(아웃박스 패턴)
├── monitoring/       # BacklogSource(밀린 일을 세는 계약), BacklogMetrics(지표로 내보내기)
└── presentation/     # ErrorResponse, GlobalExceptionHandler (횡단 관심사), KoreaTime(응답의 시각을 한국 시간으로)
memo/
├── presentation/     # ~Controller, ~Request/~Response DTO
├── application/      # ~Service (@Transactional), 필요 시 ~Facade
├── domain/           # @Entity (도메인 모델과 영속 모델 통합), 도메인 예외
└── infrastructure/   # Spring Data 리포지토리, 외부 연동 (복잡한 조회는 ~QueryRepository 분리)
```

### 의존성 규칙 (위반 금지)

- 허용 방향: `presentation → application → (domain, infrastructure)`. 역방향 금지.
- presentation이 infrastructure(리포지토리)를 직접 호출하지 않는다.
- `@Entity`를 API 응답으로 직접 노출하지 않는다. 반드시 Response DTO로 변환한다.
- 엔티티 상태 변경은 세터가 아니라 의도가 드러나는 메서드(예: `update()`)로만 한다. 수정은 더티 체킹을 사용한다 (save 재호출 금지).
- Service는 클래스 레벨 `@Transactional(readOnly = true)`, 쓰기 메서드에만 `@Transactional`을 재선언한다.

### Facade 규칙

- Facade는 하나의 유스케이스가 둘 이상의 Service를 조합할 때만 만든다. 그 전에는 Controller → Service 직행.
- Service끼리는 서로 호출하지 않는다. 조합이 필요하면 Facade로 승격한다.

### 도메인 간 접근 규칙

- 다른 도메인은 반드시 그쪽 application(Service)을 통해서만 접근한다. 남의 리포지토리/엔티티 직접 접근 금지.
- 도메인 경계를 넘는 엔티티 참조는 객체 연관관계 대신 id(Long)로만 한다. 연관관계는 같은 도메인 안에서만.
- 도메인 간 순환 의존이 생기면 id 참조로 낮추거나 Spring 이벤트로 방향을 끊는다.

### 네이밍 컨벤션

- `~Controller` / `~Service` / `~Facade` / `~Repository` / `~QueryRepository`
- 요청/응답 DTO: `~Request`, `~Response` (presentation에 위치)
- 도메인 예외는 common의 부모 예외(예: NotFoundException)를 상속한다.

### 에러 처리 컨벤션

- 모든 에러 응답은 `ErrorResponse(code, message, fieldErrors)` 형식으로 통일한다 (GlobalExceptionHandler가 변환).
- "찾을 수 없음" 등 실패는 도메인 예외(예: MemoNotFoundException)로 던지고, 컨트롤러에서 개별 처리하지 않는다.
- 입력 검증은 Request DTO의 Bean Validation 어노테이션 + `@Valid`로 문 앞에서 거절한다.

### Spring Boot 4 주의점

- 테스트 자동구성이 기술별 모듈로 분리됨: `@AutoConfigureMockMvc`는
  `org.springframework.boot.webmvc.test.autoconfigure` 패키지이며
  `testImplementation("org.springframework.boot:spring-boot-webmvc-test")` 의존성이 필요하다.

### 모듈 정책

모듈은 "누가 일을 시작하는가"로만 나눴다. `:core` 안은 도메인별 모듈로 나누지 않았다.
그래서 `:core` 안의 도메인 경계(남의 리포지토리·엔티티 직접 접근 금지)는 컴파일러가 막지 않는다.
그 경계 위반은 코드 리뷰(필요시 Konsist/ArchUnit 테스트)로 잡는다.
실행 모듈은 셋이다. 따로 띄울 때는 api-server와 worker-server, 한 프로그램으로 띄울 때는 all-in-one을 쓴다.
이미지에 담을 실행 모듈은 Dockerfile의 인자로 고른다 (`--build-arg APP=api-server`. 기본은 all-in-one이고 CI는 기본을 쓴다).

## 작업 규칙

- 새 클래스/인터페이스/의존성이 필요하면 구현 전에 사용자에게 확인받는다.
- `@Scheduled` 메서드를 추가하면 `spring.task.scheduling.pool.size`도 함께 올린다. 그 값은 실행 모듈의 application.properties에 있다
  (그 프로그램의 주기 작업의 수와 같게 둔다. 지금 all-in-one 6, worker-server 6, api-server 1).
  올리지 않으면 주기 작업이 스레드를 두고 서로를 기다린다. 주기 작업의 목록은 `ActuatorTest`, `WorkerServerTest`, `ApiServerTest`가 고정한다.
- `@Scheduled` 메서드를 추가할 때 그 작업의 종류를 먼저 정한다: 나눠서 하는 일(skip locked), 프로그램마다 해야 하는 일(장치 없음), 한 번만 하면 되는 일(`@SchedulerLock`).
  정한 뒤에 `SchedulerLockTest`의 목록에 그 메서드를 추가한다 (추가하지 않으면 그 테스트가 실패한다).
  잠금을 붙였으면 그 이름을 `SchedulerLockConfig.LOCK_NAMES`에도 추가한다.
- 서버 검증 시 사용자가 IntelliJ에서 8080으로 서버를 띄워둔 경우가 많다. Claude가 검증용 서버를 띄울 때는 `JWT_SECRET=$(openssl rand -base64 48) ./gradlew :apps:all-in-one:bootRun --args='--server.port=8081 --management.server.port=9081'`(compose의 db가 떠 있어야 함) 또는 `JWT_SECRET=$(openssl rand -base64 48) APP_PORT=8082 APP_MANAGEMENT_PORT=9082 WORKER_MANAGEMENT_PORT=9083 docker compose up -d`를 사용하고, 검증 후 반드시 종료한다. 관리 포트도 바꿔야 한다 (사용자의 서버가 9080을 쓰고 있으면 검증용 서버가 시작하지 못한다).
- API 수동 테스트 요청 모음: 프로젝트 루트 `memos.http`
- 앱(CMP: Android·iOS) 연동 가이드: `docs/app-api-guide.md`(동작 규칙) + `docs/openapi.json`(형식). API를 바꾸면 둘 다 갱신한다.
- API 문서: springdoc이 컨트롤러·DTO에서 자동 생성한다. 로컬 `http://localhost:8080/swagger-ui.html`.
  설정은 `common/config/OpenApiConfig.kt` (공개 API 판정은 SecurityConfig의 permitAll과 맞춘다).
  메모 API는 문서에서 제외(`springdoc.paths-to-exclude`). 출시 전까지 EC2는 개발 서버라 Swagger를 켜 두고,
  운영 전환 시 환경변수로 끈다 (`docs/dubbing-todo.md` 0번). 검증은 `OpenApiDocsTest`.
