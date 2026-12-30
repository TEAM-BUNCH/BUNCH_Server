# 017 운영 앱과 운영 데이터, 개발 환경을 분리한다

accepted · dev 반영 2026-12-14 · 기록 2026-12-30

## 배경

한 서버에서 개발·운영 JVM이 동시에 실행되면서 메모리를 두고 경합했다.
개발 환경의 장애가 운영 데이터에 미치는 영향도 줄여야 했다.

## 결정

가비아 운영 앱과 PostgreSQL·Redis를 서로 다른 호스트에 배치하고 VPC로 연결한다.
홈서버는 개발 앱과 전용 데이터 서비스를 함께 실행한다.
개발과 운영은 R2 버킷도 분리한다.

## 대안과 변화

앱 배포는 운영 DB를 건드리지 않는다.
사용자 요청은 Cloudflare Tunnel과 Nginx를 거치고 CI는 Tailscale 위 SSH를 사용한다.
AWS 이전은 향후 전환 시나리오다.

## 결과와 재검토

관리할 호스트와 네트워크 장애 지점이 늘어난다.
블루그린은 운영 호스트 전체의 장애를 해결하지 않는다.
호스트 장애 중에도 서비스를 유지해야 할 때 배치를 재검토한다.

## 근거

[#314](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/314)

[environments.md](../specs/environments.md) · [infra-handoff.md](../infra-handoff.md) · [README.md](../../deploy/README.md)
