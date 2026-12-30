# 016 사진은 R2로 직접 전송하고 서버가 완료를 판정한다

accepted · dev 반영 2026-12-13 · 기록 2026-12-30

## 배경

서버가 사진함 multipart 요청을 중계하면 사진 바이트가 앱 서버를 거친다.
백그라운드 전송에서는 파일을 보낸 뒤 앱이 완료 요청을 보내지 못할 수 있다.

## 결정

서버가 임시 객체용 서명 PUT을 발급하고 클라이언트가 R2로 보낸다.
완료 요청 또는 서버의 세션 점검을 거쳐 검증·변환·저장을 진행한다.
전송 성공만으로 `READY`를 표시하지 않는다.
[클라이언트의 전송 책임](https://github.com/TEAM-BUNCH/BUNCH_Client/blob/develop/docs/decisions/records/033-shell-background-photo-upload.md)과 함께 확인한다.

## 대안과 변화

12월 15일 일괄 발급, 16일 자동 확정과 만료 처리를 추가했다.
29일 dev에서 사진함의 기존 multipart 경로를 제거했다.
가입·프로필 multipart는 별도 계약이다.

## 결과와 재검토

중계 부담을 줄인 대신 중복 확정과 만료 세션, 잘못된 임시 객체를 처리해야 한다.
지원 앱 버전이나 백그라운드 전송 방식이 바뀌면 완료 누락과 재시도 경로를 확인한다.

## 근거

[#308](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/308) · [#318](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/318) · [#322](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/322) · [#352](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/352)

[photo-box.md](../specs/photo-box.md) · [photo-box-api.md](../specs/photo-box-api.md) · [PhotoUploadSessionSweeper.kt](../../src/main/kotlin/com/bunch/photo/infra/PhotoUploadSessionSweeper.kt)
