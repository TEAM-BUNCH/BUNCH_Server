# 007. 앱 내 알림과 기기별 푸시 아웃박스

accepted · dev 반영 2026-11-04 · 기록 2026-12-30

**업무 변경과 함께 발송 대상 기기마다 `push_jobs`에 한 건씩 기록한다.** 커밋이 끝나면 `PushWorker`가 수신 조건을 다시 확인하고 DB 트랜잭션 밖에서 APNs 또는 FCM을 호출한다.

## 한 번의 가입으로 생기는 두 종류의 기록

멤버가 번치에 가입하면 알림을 받을 회원의 앱 내 알림함에 가입 소식이 남는다. 그 회원이 푸시를 껐거나 등록한 기기가 없어도 알림은 쌓인다. 반대로 내보내짐이나 번치 삭제 안내는 앱 내 알림 없이 발송에 필요한 문구와 이동 대상만 작업에 담는다.

아래는 가입 알림을 받을 회원 한 명의 처리 흐름이다.

```mermaid
sequenceDiagram
    participant S as 가입 처리
    participant D as PostgreSQL
    participant W as PushWorker
    participant A as APNs
    S->>D: 가입과 앱 내 알림 저장
    opt 수신 설정과 기기 권한이 허용됨
        S->>D: 현재 기기별 push_jobs 등록
    end
    alt 저장 실패
        S->>D: 가입과 알림 및 작업 모두 롤백
    else 저장 성공
        S->>D: 함께 커밋
        loop 발송 시각이 된 작업마다
            W->>D: 작업 조회와 기기 귀속 및 수신 조건 재확인
            alt 수신 조건 상실
                W->>D: CANCELLED 기록
            else 발송 가능
                W->>D: 시도 횟수와 다음 시각 커밋
                W->>A: 푸시 전송
                A-->>W: 접수 또는 오류 응답
                W->>D: 접수 성공 또는 재시도·실패 기록
            end
        end
    end
```

등록에 실패하면 가입까지 롤백해야 하는 비용이 있다. 반면 APNs 장애는 이미 끝난 가입을 되돌리지 않는다. 커밋 전에 직접 전송하면 가입이 롤백돼도 푸시만 도착할 수 있고, 커밋 후 기록 없이 호출하면 그 사이 서버가 멈췄을 때 발송 대상을 잃는다. 두 경우는 동작 비교다.

## 기기마다 다시 판단하는 이유

계정의 푸시 설정은 여러 기기가 공유하지만 설치별 권한과 로그인 세션은 다르다. `(수신 회원, 기기, 중복 키)` 조합에 유일 제약을 두고, 나중에 등록한 기기에 과거 알림을 소급 발송하지 않는다. 앱에서 알림을 읽어도 대기 중인 푸시는 유지한다.

대기 중 해당 카테고리를 끄거나 기기가 다른 계정에 귀속되면 전송을 취소한다. 이전 전송의 기기 무효 응답이 늦게 와도 회원과 등록 정보가 시도 당시와 일치할 때만 기기 등록을 지운다. 새로 등록한 기기가 이전 응답 때문에 사라지는 일을 막는다.

## 중복 방지의 한계

APNs가 접수한 뒤 서버가 응답을 기록하지 못하면 같은 작업을 다시 보낼 수 있다. `SENT`는 APNs가 요청을 받아들였다는 뜻이다. 기기 도착이나 정확히 한 번의 표시까지 보장하지 않는다. 일시 오류는 만료 시각과 횟수 한도 안에서 재시도하고, 기기별로 결과를 따로 남긴다.

발송 채널이 늘어나면 기기 귀속과 취소 조건, 성공 응답의 의미가 같은지 먼저 확인한다. 이 기준이 다르면 공통 재시도 규칙을 적용해도 되는지 재검토한다.

## 신규 앱의 발송 경로 통일 (#360)

신규 iOS·Android의 서버 발송 경로는 FCM HTTP v1 하나다. [RNFirebase Messaging](https://rnfirebase.io/messaging/usage)이
[등록 콜백 기반 FID](https://firebase.google.com/docs/cloud-messaging/migrate/tokens-to-fids)를 지원하므로
등록 토큰 폴백은 두지 않는다. 기존 배포 iOS 앱의 직접 APNs는 설치별 전환이 끝날 때까지 유지한다.
V82의 FCM_IOS와 FCM_ANDROID는 표시 형식과 만료 헤더를 구분한다. 환경·프로젝트가 같으면 같은 FID는
플랫폼과 무관하게 한 기기에만 귀속된다. topic은 기존 APNs 앱 topic 또는 서버 지정 프로젝트 ID다.

기존 JDK HTTP와 JWT, 기기 귀속·취소·만료·접수 규칙을 재사용한다. 저장 payload를 유지해 댓글 가림과
활동 합산이 양쪽에 반영된다. 발송 직전에만 형식을 바꾸며 FCM 지연이 직접 APNs 폴링을 막지 않도록 분리한다.
한 설치에서 두 경로로 동시에 보내지 않는다. 전환 전후로 이미 접수된 알림의 도착 순서는 보장할 수 없다.
[활성화·롤백과 호환 경로 제거 조건](../operations/environments.md#공통-fcm-활성화와-롤백-360)을 따른다.

## 근거

- [알림 저장 #57](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/57) · [기기별 푸시 #65](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/65) · [카테고리 설정 #120](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/120)
- [푸시 계약](../specs/notification/push.md) · [알림 저장 계약](../specs/notification/storage.md) · [작업 등록](../../src/main/kotlin/com/bunch/push/application/PushJobWriter.kt) · [전송과 결과 처리](../../src/main/kotlin/com/bunch/push/infra/PushWorker.kt)
- [가입과 알림의 원자성 테스트](../../src/test/kotlin/com/bunch/notification/NotificationPushAtomicIntegrationTest.kt) · [기기 재등록·취소·재시도 테스트](../../src/test/kotlin/com/bunch/push/PushWorkerIntegrationTest.kt)
