# 004 앱과 DB 장애를 서비스 밖에서 관측한다

accepted · dev 반영 2026-10-24 · 기록 2026-12-30

## 배경

앱이 멈추면 앱 자신의 로그만으로 장애를 알리기 어렵다.
DB 호스트를 분리한 뒤에는 수집 경로 자체가 끊긴 경우와 DB 장애도 구별해야 한다.

## 결정

Prometheus가 지표를 수집하고 Grafana가 규칙을 평가해 Discord로 알린다.
로그는 Alloy와 Loki로 조회한다.
12월 26일에는 DB와 백업 상태를 감시 범위에 추가했다.

## 대안과 변화

DB 호스트에 공개 수집 포트를 열지 않는다.
DB에서 통계를 파일로 갱신하고 앱 호스트의 브리지가 제한된 SSH 경로로 읽는다.
수집 성공과 파일의 최신성을 따로 확인한다.

## 결과와 재검토

앱 프로세스 장애를 감지할 수 있지만 운영 앱 호스트 전체가 멈추면 알림도 중단될 수 있다.
호스트 장애까지 탐지해야 할 때 독립 감시 위치를 검토한다.

## 근거

[#14](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/14) · [#301](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/301)

[monitoring.md](../specs/monitoring.md) · [infra-handoff.md](../infra-handoff.md)
