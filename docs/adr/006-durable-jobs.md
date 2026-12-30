# 006 재시도할 작업을 PostgreSQL에 기록한다

accepted · dev 반영 2026-10-29 · 기록 2026-12-30

## 배경

사진 후처리와 파일 정리는 요청이 끝난 뒤에도 계속돼야 한다.
서버가 재시작하거나 실행기가 처리 중 멈춰도 할 일을 찾을 수 있어야 한다.

## 결정

`async_jobs`에 대상과 상태를 기록한다.
실행기는 `FOR UPDATE SKIP LOCKED`로 작업을 짧게 점유하고 트랜잭션을 끝낸 뒤 처리한다.
점유 기한이 지나면 다른 실행기가 회수할 수 있다.

## 대안과 변화

메모리에만 작업을 보관하면 재시작 때 유실된다.
별도 메시지 브로커를 운영하지 않고 기존 PostgreSQL에서 중복 등록 방지와 재시도 시점을 관리한다.

## 결과와 재검토

점유 만료 후 같은 작업이 재실행될 수 있어 처리기는 멱등해야 한다.
대기 시간이 늘면 처리 비용과 DB 점유 경합을 먼저 구분하고 실행기나 큐 분리를 검토한다.

## 근거

[#40](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/40)

[async-processing.md](../specs/async-processing.md) · [AsyncJobRepository.kt](../../src/main/kotlin/com/bunch/global/job/AsyncJobRepository.kt)
