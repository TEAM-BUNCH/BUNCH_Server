# 016. 사진함의 R2 직접 업로드와 서버 완료 판정

accepted · dev 반영 2026-12-13 · 기록 2026-12-30

## 파일 전송과 사진 저장이 끝나는 시점

기존 multipart 방식에서는 앱 서버가 사진을 한 장씩 받아 저장소로 보냈다.
이제 앱이 R2에 임시 JPEG를 직접 보낸다. 앱 서버의 요청 처리 부담은 줄지만, 서버는 여전히 파일을 읽고 검증·변환해야 한다.
**PUT 성공은 임시 파일이 도착했다는 뜻이다.** 앱은 서버가 `READY`와 사진 ID를 반환해야 저장이 끝난 것으로 판단한다.

## 사진 한 장의 처리 흐름

```mermaid
flowchart TD
    A["앱에서 업로드 발급 요청"] --> B{"같은 번치에 파일 해시가 일치하는 사진이 있는가?"}
    B -->|있음| R["READY · 기존 또는 새 사진 ID"]
    B -->|없음| P["PRESIGNED · 임시 객체용 서명 URL 발급"]
    P --> U["앱이 R2에 직접 PUT"]
    U --> C["앱의 complete 요청"]
    P --> S["서버가 미완료 세션 점검"]
    C --> H["서버가 R2 HEAD로 임시 객체 확인"]
    S --> H
    H -->|조건 일치| J["PROCESSING · 변환 작업 등록"]
    J --> W["파일 검증 및 중복 확인, 필요 시 WebP 변환과 저장"]
    W -->|저장 또는 합치기 성공| R
    W -->|입력 오류 또는 재시도 소진| F["FAILED"]
    H -->|서버 점검에서 유예 만료 후에도 유효한 파일 없음| F
```

1. 서버는 소속과 한도를 확인한다. 이미 저장된 파일로 판정하면 올린 사람을 추가하거나 기존 결과를 돌려주고 전송을 생략한다.
   새 파일은 사진마다 업로드 세션을 만든다. 일괄 요청도 한 장의 실패가 다른 장의 성공을 취소하지 않는다.
2. 앱이 완료를 알리면 세션 소유자와 만료 여부를 확인하고 R2에서 파일 크기와 형식 정보가 맞는지 본다.
   앱 요청과 서버 점검이 겹쳐도 `PRESIGNED`를 `PROCESSING`으로 바꾼 쪽만 같은 트랜잭션에서 작업을 등록한다.
   이미 전환된 세션에 다시 완료를 알리면 현재 상태를 돌려준다.
3. 작업 실행기는 실제 바이트와 요청에 포함된 파일 해시를 검증한다. 새 사진의 WebP 보관본과 썸네일은 DB 트랜잭션 밖에서 쓴다.
   저장 시 소속·중복·한도를 다시 확인하고 사진 ID와 처리 결과를 세션에 기록한다. 종료 후 임시 파일 삭제를 시도한다.

## 완료 통보가 빠지거나 저장이 실패하면

- **동작 비교**로 보면 앱의 완료 통보만 기다릴 경우 백그라운드 PUT 직후 앱이 종료되면 파일이 있어도 처리가 멈춘다.
  서버는 일정 시간이 지난 세션을 직접 점검한다. 그만큼 R2 조회가 늘어난다.
- 점검 중 R2 조회 자체가 실패하면 유예 기간이 지났어도 세션을 유지한다. 조회에 성공했는데도 유효한 파일이 없을 때만
  유예 기간이 지난 세션을 실패로 닫는다. 처리 중 손상된 JPEG는 즉시 실패하고, 저장소 장애는 재시도한다.
- 발급만으로 한도를 예약하지 않는다. 두 기기가 마지막 한 자리를 두고 각각 발급받으면 늦게 저장하는 사진은 전송 후에도 실패할 수 있다.

## 전환 이력과 재검토 조건

2026-12-15에 발급과 완료 통보를 일괄 처리할 수 있게 했고, 12월 16일에 자동 확정과 만료 처리를 추가했다.
12월 29일에는 dev에서 사진함 multipart 경로를 제거했다. 구버전 iOS와 웹의 요청 변환은 Client BFF가 맡고,
가입·프로필 multipart는 별도 계약으로 유지한다.
지원 앱 버전이나 백그라운드 전송 방식이 바뀌면 완료 통보 누락, 늦은 재시도, 임시 파일의 보관 기간을 함께 확인한다.

## 근거

- [#308 직접 업로드](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/308) · [#318 일괄 요청](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/318) · [#322 자동 확정·만료](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/322) · [#352 사진함 multipart 제거](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/352)
- [사진함 저장 규칙](../specs/photo/upload.md) · [사진함 API](../specs/photo/upload-api.md) · [비동기 처리](../specs/common/jobs.md) · [클라이언트의 전송 책임](https://github.com/TEAM-BUNCH/BUNCH_Client/blob/develop/docs/decisions/records/033-shell-background-photo-upload.md)
- [발급·완료 요청](../../src/main/kotlin/com/bunch/photo/application/PhotoPresignedUploadService.kt) · [세션 점검](../../src/main/kotlin/com/bunch/photo/infra/PhotoUploadSessionSweeper.kt) · [비동기 검증·저장](../../src/main/kotlin/com/bunch/photo/application/PhotoUploadAsyncJobHandler.kt)
- [직접 업로드 테스트](../../src/test/kotlin/com/bunch/photo/PhotoPresignedUploadIntegrationTest.kt) · [일괄 처리 테스트](../../src/test/kotlin/com/bunch/photo/PhotoPresignedBatchUploadIntegrationTest.kt) · [완료 누락·장애·동시 업로드 테스트](../../src/test/kotlin/com/bunch/photo/PhotoUploadSessionSweeperIntegrationTest.kt)
