# 019. 신규 앱 FCM 발송과 직접 APNs 전환

proposed · [#360](https://github.com/TEAM-BUNCH/BUNCH_Server/issues/360) · [PR #363](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/363)

## 같은 기기에 두 번 보내지 않으려면

[007의 기기별 outbox](007-push-outbox.md)는 유지한다. 당시 서버는 APNs로 직접 발송했다.
신규 iOS·Android 앱은 [RNFirebase Messaging](https://rnfirebase.io/messaging/usage)에서 등록한 FID로
FCM HTTP v1을 사용한다. 기존 iOS 앱에는 FID가 없으므로 전환이 끝날 때까지 직접 APNs를 지원한다.

## 설치별로 한 경로만 선택한다

같은 설치 UUID의 등록을 교체할 때 이전 대기를 취소하고 활성 FCM 등록을 과거 APNs PUT으로 되돌리지 않는다.
플랫폼별로 별도 큐를 만들면 댓글 가림·활동 합산·수신 조건을 두 곳에서 맞춰야 한다.
대신 기존 저장 형식을 유지하고 전송 시점에만 플랫폼별 형식으로 변환한다.
FCM 지연이 APNs 폴링을 점유하지 않도록 실행을 분리한다.

## 전환 비용

이미 발송한 알림은 회수할 수 없다. FCM을 꺼도 이전 APNs 등록은 복원되지 않는다.
기존 FCM 기기의 작업은 24시간 안에 재개할 수 있도록 유지하고 기한이 지나면 발송 없이 만료한다.
그동안 직접 APNs 조회 비용이 늘어날 수 있다. [푸시 계약](../specs/notification/push.md)과
[활성화·롤백 및 직접 APNs 제거 조건](../operations/environments.md#공통-fcm-활성화와-롤백-360)을 따른다.
