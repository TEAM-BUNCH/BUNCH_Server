# 006. PostgreSQL 기반 비동기 작업 상태와 재시도

accepted · dev 반영 2026-10-29 · 기록 2026-12-30

**사진 후처리나 파일 정리가 필요해지면 업무 데이터를 바꾸는 트랜잭션에서 `async_jobs`에 작업을 등록한다.** 실행기는 처리할 행을 짧게 잠가 점유한 뒤, 잠금을 풀고 실제 작업을 수행한다.

## 서버가 멈춰도 남아야 하는 것

사진 업로드 세션을 처리 중으로 바꾼 직후 서버가 멈추면, 재시작한 서버는 어떤 파일을 처리해야 하는지 알아야 한다. 반대로 세션 변경이 롤백되면 후처리도 시작해서는 안 된다. 그래서 작업 등록에는 호출자의 트랜잭션이 필요하다.

같은 종류와 대상에 대해서는 부분 유일 인덱스로 `PENDING` 또는 `RUNNING`인 행을 하나만 허용한다. 처리 중에 같은 요청이 와도 다음 실행이 추가로 예약되지 않으므로 처리기는 실행 시점에 대상의 최신 상태를 읽는다. 작업이 끝난 뒤에는 같은 키로 다시 등록할 수 있다.

## 점유와 실행을 나누는 이유

실행기는 `FOR UPDATE SKIP LOCKED`로 다른 실행기가 잠근 행을 건너뛴다. 시도 횟수(`attempts`)를 올리고 점유 기한(`lease_until`)을 정한 뒤 커밋한다. 이미지 변환이나 저장소 응답을 기다리는 동안 작업 행의 잠금을 유지할 필요가 없다.

```mermaid
stateDiagram-v2
    [*] --> PENDING : 업무 변경과 함께 등록
    PENDING --> RUNNING : 실행 시각 도달 후 점유
    RUNNING --> SUCCEEDED : 처리기 정상 반환
    RUNNING --> PENDING : 재시도 가능한 실패
    RUNNING --> RUNNING : 기한 만료 후 남은 횟수로 재점유
    RUNNING --> FAILED : 처리기 없음 또는 마지막 시도 실패·만료
    SUCCEEDED --> [*]
    FAILED --> [*]
```

실패할 때마다 다음 실행까지의 간격을 두 배로 늘리되 한 시간을 넘기지 않는다. 커밋 직후 실행기를 깨우는 신호를 놓쳐도 주기 조회가 남은 작업을 찾는다.

## 늦게 끝난 시도와 중복 실행

첫 실행기가 파일을 저장하고 결과를 기록하기 전에 멈추면 두 번째 실행기가 기한이 지난 작업을 가져간다. 첫 실행기가 뒤늦게 돌아와도 `RUNNING` 상태와 시도 번호가 모두 일치해야 결과를 쓸 수 있다. 이 조건은 이미 일어난 파일 쓰기까지 되돌리지는 못한다. 처리기는 같은 작업을 다시 실행해도 안전해야 한다.

[사진 직접 업로드](016-direct-photo-upload.md)가 한 예다. 처리기는 `PROCESSING`인 세션만 처리한다. 잘못된 이미지라면 세션을 `FAILED`로 바꾸고 정상 반환하므로 작업 자체는 `SUCCEEDED`로 끝날 수 있다. 일시적인 저장소 오류라면 예외를 실행기에 전달해 재시도한다.

## 비용과 재검토 조건

메모리에만 등록하면 재시작 시 대기 작업이 사라진다. 이는 동작 비교다. 현재는 별도 메시지 브로커 없이 PostgreSQL에서 등록과 복구를 처리하는 대신, 작업이 없어도 조회가 발생하고 업무 쿼리와 DB 자원을 나눠 쓴다.

대기가 길어지면 처리기 실행 시간과 작업 점유 쿼리 지연을 따로 확인한다. 변환이 느리면 실행기 처리량을, 점유 경합이 업무 요청까지 지연시키면 큐 분리를 검토한다.

## 근거

- [공통 작업 기반 #40](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/40) · [직접 업로드와 커밋 후 실행 #308](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/308) · [비동기 작업 계약](../specs/common/jobs.md)
- [작업 등록](../../src/main/kotlin/com/bunch/global/job/AsyncJobService.kt) · [점유와 결과 갱신 SQL](../../src/main/kotlin/com/bunch/global/job/AsyncJobRepository.kt) · [실행기](../../src/main/kotlin/com/bunch/global/job/AsyncJobWorker.kt) · [업로드 처리기](../../src/main/kotlin/com/bunch/photo/application/PhotoUploadAsyncJobHandler.kt)
- [롤백·동시 점유·늦은 결과 테스트](../../src/test/kotlin/com/bunch/global/job/AsyncJobIntegrationTest.kt) · [잘못된 이미지와 저장소 장애 테스트](../../src/test/kotlin/com/bunch/photo/PhotoPresignedUploadIntegrationTest.kt)
