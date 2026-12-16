package io.github.qkqnfld.information_management.common.presentation

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** 응답의 시각이 쓰는 시간대. 앱과의 약속이다 (docs/app-api-guide.md의 "날짜·시간"). */
private val KOREA: ZoneId = ZoneId.of("Asia/Seoul")

/**
 * 순간(Instant)을 응답에 넣을 한국 시간으로 바꾼다.
 *
 * 서버는 시각을 순간으로 저장하고 비교한다. 순간에는 시간대가 없다.
 * 응답의 시각은 시간대 표시가 없는 한국 시간이다 (예: "2026-11-02T15:40:43.105877").
 * 그래서 응답 DTO를 만들 때 이 함수로 바꾼다. 바꾸는 곳은 응답 DTO뿐이다.
 *
 * 시간대를 이 파일에 적어 둔다. 프로그램의 기본 시간대(환경변수 TZ)를 쓰지 않는다.
 * 그래서 프로그램의 시간대가 달라도 응답의 시각은 같다.
 */
fun Instant.toKoreaTime(): LocalDateTime = LocalDateTime.ofInstant(this, KOREA)
