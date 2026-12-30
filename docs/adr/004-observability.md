# 004. 앱·DB·백업 장애의 수집 경로와 알림 기준

accepted · dev 반영 2026-10-24 · 기록 2026-12-30

## 첫 오류와 수집 중단의 구분

앱이 5xx를 반환한 경우와 앱이 멈춰 응답조차 남기지 못한 경우는 감지 방법이 다르다.
앱 프로세스 밖에서 요청 종료 로그와 메트릭을 따로 수집한다.
Grafana가 두 경로의 규칙을 평가하고 Discord로 알린다.

```mermaid
flowchart TD
    LOG["두 앱 슬롯의 요청 종료 로그"] --> AL["Alloy"] --> L["Loki"]
    APP["활성 슬롯의 메트릭"] --> N["Nginx 내부 관리 경로"] --> P["Prometheus"]
    DB["DB 호스트의 주기적 수집"] --> F["통계와 백업 상태 집계 파일"]
    F -->|SSH 강제 명령으로 읽기| B["앱 호스트의 브리지"] --> P
    L --> G["Grafana 규칙 평가"]
    P --> G
    G --> D["Discord"]
```

- **첫 5xx**는 Loki에서 최근 1분의 요청 종료 로그를 집계한다. WARN으로 기록된 5xx도 잡고,
  요청과 무관한 ERROR는 세지 않는다. 이전 수집값이 없어도 첫 실패 한 건으로 알릴 수 있다.
  전환 직후 이전 슬롯에서 끝난 요청을 놓치지 않도록 두 슬롯의 로그를 함께 읽는다.
- **앱 수집 중단**은 Prometheus가 Nginx를 통해 활성 슬롯의 지표를 읽지 못하거나 수집 대상이 사라진 상태가
  1분간 이어질 때 알린다. `up=1`은 지표를 읽었다는 뜻이다. 외부에서 API가 정상 응답한다는 보장은 없다.

## DB의 응답과 집계 파일의 최신성

2026-12-26에 DB 호스트의 자원, PostgreSQL·Redis 내부 조회, 백업 상태를 감시 범위에 추가했다.
DB 호스트가 주기적으로 집계 파일을 교체한다. 앱 호스트의 브리지는 SSH 강제 명령으로 이 파일만 읽는다.

**동작 비교** — DB 호스트에 수집용 포트를 직접 열면 브리지를 거치지 않아도 된다.
현재 경로는 DB에 새 공개 포트를 열지 않는 대신 타이머가 멈춰도 브리지가 마지막 파일을 계속 반환할 수 있다.
그래서 수집 실패·대상 소실과 함께 파일의 생성 시각도 검사한다. 집계값이 120초 이상 오래된 상태가
1분간 이어지면 DB 수집 중단으로 알린다. 개별 지표가 끊기면 해당 규칙은 직전 상태를 유지한다.

DB 내부 조회가 성공해도 앱에서 DB까지 연결되는지는 따로 확인해야 한다.
백업 파일과 체크섬 검사를 통과해도 [실제 복원](018-database-recovery.md)은 별도 검증이 필요하다.

## 운영에서 확인한 실패와 감시 범위

[운영 기록](../infra-handoff.md)에는 설정 파일이 있어도 Grafana에 등록된 규칙이 0개여서 다시 불러온 사례가 있다.
파일 검증, 규칙 등록·평가, 실제 알림 수신을 나누어 확인한다.
2026-12-26에는 앱 규칙 2개와 DB 규칙 10개를 확인하고 임시 규칙으로 발생·복구 알림을 검증했다.

로그가 집계 창보다 늦게 도착하면 첫 5xx를 놓칠 수 있다.
앱 호스트 전체가 멈추면 같은 곳의 Grafana도 알림을 보낼 수 없다.
호스트 장애나 외부 접속 경로까지 감지해야 할 때 독립된 위치에서의 감시를 검토한다.

## 근거

[#14](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/14) · [#301](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/301)

[monitoring.md](../operations/monitoring.md) · [infra-handoff.md](../infra-handoff.md)

- [로그 수집](../../deploy/monitoring/config.alloy) · [지표 수집](../../deploy/monitoring/prometheus.yaml) · [DB 브리지](../../deploy/monitoring/db/bridge.py) · [알림 규칙](../../deploy/monitoring/grafana/provisioning/alerting/rules.json)
- [알림 통합 테스트](../../deploy/monitoring/smoke_test.py) · [백업 상태 판정 테스트](../../deploy/monitoring/db/test_collect.py)
