# syntax=docker/dockerfile:1

# 이미지에 담을 실행 모듈. apps/ 아래의 폴더 이름이다.
#   all-in-one    (기본) 한 프로그램이 요청도 받고 백그라운드 일도 한다. CI가 이 이미지를 만든다
#   api-server    요청을 받는 프로그램
#   worker-server 백그라운드 일을 하는 프로그램
# 고르는 방법: docker build --build-arg APP=api-server .   (compose.yaml은 build.args로 넘긴다)
# ARG: 이미지를 만들 때 밖에서 넘기는 값이다. FROM 앞에서 선언한 ARG는 각 단계에서 다시 선언해야 쓸 수 있다.
ARG APP=all-in-one

# ---------- 1단계: 빌드 (JDK 필요) ----------
FROM eclipse-temurin:21-jdk AS builder
ARG APP
WORKDIR /app

COPY . .
# --mount=type=cache: Gradle 캐시를 빌드 간에 재사용해서 매번 의존성을 새로 받지 않는다.
# 고른 실행 모듈의 bootJar만 실행한다 — build와 달리 실행 가능한 jar 하나만 만들어져 아래 COPY가 단순해진다.
# 그 모듈이 담는 라이브러리 모듈(:core와 :api, :worker 중 필요한 것)은 Gradle이 먼저 빌드해서 jar 안에 넣는다.
RUN --mount=type=cache,target=/root/.gradle ./gradlew :apps:${APP}:bootJar --no-daemon

# ---------- 2단계: 실행 (JRE면 충분) ----------
# 빌드 도구(JDK, Gradle, 소스)는 최종 이미지에 남지 않는다 → 이미지가 작고 공격 표면도 좁다
FROM eclipse-temurin:21-jre
ARG APP
WORKDIR /app

COPY --from=builder /app/apps/${APP}/build/libs/*.jar app.jar

# 컨테이너를 root로 돌리지 않는 것이 보안 기본기.
# H2 파일 DB(./data)를 쓸 수 있도록 작업 디렉토리 소유권을 넘긴다.
RUN useradd --system --create-home appuser && chown -R appuser:appuser /app
USER appuser

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
