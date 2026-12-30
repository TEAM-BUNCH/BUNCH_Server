# 007 알림 저장과 기기별 푸시 전송을 분리한다

accepted · dev 반영 2026-11-04 · 기록 2026-12-30

## 배경

앱 내 알림은 보존해야 하지만 APNs 호출은 기기 상태와 네트워크에 따라 실패할 수 있다.
롤백한 변경에 대한 푸시가 먼저 나가서도 안 된다.

## 결정

발송 대상이면 도메인 변경과 같은 DB 트랜잭션에 기기별 `push_jobs`를 등록한다.
`PushWorker`가 트랜잭션 밖에서 전송한다.
설치 단위 귀속과 수신 설정을 반영한다.

## 대안과 변화

요청 안에서 APNs를 직접 호출하지 않는다.
푸시 전용 테이블에서 수신자·기기·중복 키를 기준으로 발송 이력을 구별한다.

## 결과와 재검토

작업 중복 등록을 줄여도 기기 수신을 정확히 한 번 보장할 수는 없다.
다른 발송 채널을 추가할 때 기기 귀속과 재시도 기준을 공유할 수 있는지 검토한다.

## 근거

[#57](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/57) · [#65](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/65) · [#120](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/120)

[push.md](../specs/push.md) · [notification-schema.md](../specs/notification-schema.md)
