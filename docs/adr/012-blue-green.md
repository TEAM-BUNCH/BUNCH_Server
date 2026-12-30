# 012 활성 앱을 유지한 채 다음 버전을 검증한다

accepted · dev 반영 2026-12-01 · 기록 2026-12-30

## 배경

한 호스트에서 기존 앱을 먼저 내리면 새 앱이 기동에 실패한 동안 요청을 받을 수 없다.
기존 Tunnel 경로와 데이터 서비스는 유지해야 한다.

## 결정

Nginx가 한 슬롯에만 새 요청을 보낸다.
후보의 health를 확인한 뒤 전환하고 프록시를 통해 실제 슬롯을 검증한다.
기존 요청이 끝나기를 기다린 후 이전 컨테이너를 정지해 보존한다.

## 대안과 변화

후보 준비 실패 시 기존 슬롯을 유지한다.
전환 뒤 오류에는 이전 설정 복구를 시도한다.
두 슬롯에 장기간 요청을 분산하지 않는다.

## 결과와 재검토

전환 중 두 앱이 자원을 공유한다.
WebSocket은 재연결이 필요하고 앱 롤백으로 DB 스키마가 복원되지 않는다.
이전 버전과 호환되지 않는 마이그레이션은 배포 전에 분리한다.

## 근거

[#257](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/257) · [#267](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/267) · [#271](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/271)

[blue-green-deployment.md](../specs/blue-green-deployment.md) · [README.md](../../deploy/blue-green/README.md)
