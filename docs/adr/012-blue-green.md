# 012. 단일 앱 호스트의 Nginx 블루그린 배포

accepted · dev 반영 2026-12-01 · 기록 2026-12-30

**기존 앱이 요청을 받는 동안 같은 호스트에서 다음 버전을 기동하고, 응답을 확인한 뒤 Nginx가 새 요청을 보낼 슬롯을 바꾼다.**
Cloudflare Tunnel은 계속 Nginx를 바라본다. 앱을 교체할 때 DB·Redis와 데이터 볼륨은 그대로 둔다.

## 두 슬롯에 요청을 나누지 않는 이유

기존 앱을 먼저 정지하는 방식과의 **동작 비교**에서 가장 큰 차이는 기동 실패의 영향이다.
먼저 정지하면 새 JVM이 뜨거나 이전 앱을 복구할 때까지 요청을 받을 앱이 없다.
두 슬롯을 쓰면 후보가 뜨지 않아도 기존 앱이 계속 응답한다. 그 대신 전환 중에는 JVM과 DB 연결 풀이 두 개씩 필요하다.

당시 [카나리 배포를 제외한 이유](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/5bb6a58)는
공동 편집에 쓰는 STOMP 구독과 접속 상태를 각 프로세스가 메모리에 보관하기 때문이다.
두 슬롯으로 새 연결을 계속 나누면 같은 번들을 편집하는 사용자가 서로의 변경 신호를 놓칠 수 있다.

## 후보 기동과 실제 전환을 따로 확인하는 이유

Blue가 활성 슬롯인 일반 배포의 예다. 다음 배포에서는 두 슬롯의 역할이 바뀐다.

```mermaid
sequenceDiagram
    participant D as 배포 스크립트
    participant N as Nginx
    participant B as Blue 기존 앱
    participant G as Green 후보 앱
    D->>N: 기존 경로와 활성 슬롯 확인
    N->>B: 요청 전달 유지
    D->>G: 후보 기동 후 Docker 상태와 API 응답 확인
    alt 기동 검사 실패
        D->>G: 후보만 정지
        N->>B: 기존 경로 유지
    else 기동 검사 통과
        D->>N: 활성 설정 교체 후 검사와 reload
        N->>G: 새 요청 전달
        D->>N: 프록시 경유 health와 슬롯 확인
        alt 전환 확인 및 기존 요청 대기 완료
            D->>B: 정지 후 컨테이너 보존
        else 전환 검사 또는 대기 중 실패
            D->>N: 이전 설정 복구 후 경로 재확인 시도
            Note over B,G: 두 컨테이너를 남겨 원인 확인
        end
    end
```

후보의 Docker 상태가 정상이어도 API 포트가 응답하지 않을 수 있다. 그래서 API 루트도 호출한다.
인증 오류나 경로 없음도 서버가 응답했다는 증거로 인정하므로 이 검사가 로그인이나 업로드 성공까지 보장하지는 않는다.

Nginx가 reload 신호를 받아도 이전 앱이 정상 응답할 수 있다. 내부 관리 경로를 통해 health가 성공하고
`X-Bunch-Slot` 값이 정확히 하나이며 후보 이름과 일치하는지 확인한다.
기존 요청이 끝나도록 35초간 기다리면서 이 검사를 반복한 뒤 이전 앱을 정지한다.

## 전환 중 드러난 실패와 복구 기준

- **후보 기동 실패** — 환경에 따라 Compose 대기와 후속 상태 검사 중 먼저 실패하는 지점이 달랐다.
  12월 2일 두 경우 모두 후보만 정지하고 기존 경로가 유지되는지 검증하도록 테스트를 보완했다.
- **관리 경로 실패** — 같은 날 Tomcat이 Docker 서비스명 `app_green`의 밑줄을 포함한 Host를 거부하는 문제를 고쳤다.
  슬롯 이름은 유지하고 내부 관리 프록시에서만 Host를 `localhost`로 지정했다. 공개 API는 요청 호스트를 유지한다.
- **전환 후 실패** — 일반 배포에서는 이전 설정을 복원하고 경로를 다시 확인한다. 확인에 실패하면 두 슬롯을 남기고 수동으로 확인한다.
  반대로 장애 복구 중 복구 슬롯을 이미 확인했다면 대기 중 오류가 나도 장애가 난 슬롯으로 자동 복귀하지 않는다.

직전 컨테이너는 다음 배포가 그 슬롯을 교체하기 전까지 다시 시작할 수 있다. 교체한 뒤에는
[게시해 둔 커밋 SHA](013-release-images.md)를 지정해 다시 기동한다. 어느 방법도 DB 스키마를 되돌리지 않는다.
이전 버전이 읽는 열은 해당 버전으로 복귀할 필요가 없어진 뒤에 삭제한다.

## 두 앱이 겹치는 동안의 한계

후보도 요청을 받기 전에 [백그라운드 작업](006-durable-jobs.md)을 실행할 수 있어 작업 점유와 중복 처리를 확인해야 한다.
기존 WebSocket은 새 프로세스로 옮겨지지 않는다. 연결이 끊기면 재연결 후 [번들 최신 상태](../specs/bundle/presence.md)를 다시 읽는다.
호스트 장애 중에도 서비스해야 하거나 두 앱을 함께 띄울 메모리와 DB 연결 여유가 부족해지면 배치 방식을 재검토한다.

## 근거

- [블루그린 도입 #257](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/257) · [기동 실패 검증 #267](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/267) · [관리 프록시 수정 #271](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/271)
- [전환·복구 계약](../operations/deployment.md) · [운영 절차](../../deploy/blue-green/README.md) · [전환 구현](../../deploy/blue-green/deploy.py) · [Nginx 설정](../../deploy/blue-green/nginx/nginx.conf)
- [실패·복구 단위 테스트](../../deploy/blue-green/test_deploy.py) · [연속 HTTP 전환 테스트](../../deploy/blue-green/smoke_test.py)
