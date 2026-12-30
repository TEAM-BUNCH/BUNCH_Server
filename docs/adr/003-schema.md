# 003 Flyway로 스키마를 변경하고 JPA로 매핑을 검증한다

accepted · dev 반영 2026-10-17 · 기록 2026-12-30

## 배경

여러 실행 환경에서 같은 엔티티를 사용한다.
데이터 타입과 유일성 제약이 다르면 같은 요청도 환경별로 다르게 처리될 수 있다.

## 결정

PostgreSQL 스키마 변경은 순서가 있는 Flyway 마이그레이션으로 남긴다.
JPA는 기동 시 매핑을 검증한다.
첫 구성에서 선택한 제품별 비교 근거는 남아 있지 않다.

## 대안과 변화

JPA가 기동 중 테이블을 자동 수정하게 두지 않는다.
매핑 검증만으로 데이터 이관이나 모든 인덱스의 정합성을 확인할 수 없어 실제 PostgreSQL에서 전환을 검증한다.

## 결과와 재검토

새 버전이 먼저 스키마를 변경해도 기존 앱이 동작해야 한다.
열 삭제나 제약 강화 전에는 이전 슬롯과 복구 경로를 확인하고 필요하면 단계별로 변경한다.

## 근거

[#4](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/4)

[초기 구성](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/580cba61d63dbc38e8e9f4f5c6a4256884edd0ac) · [application.yml](../../src/main/resources/application.yml) · [migration](../../src/main/resources/db/migration/) · [GROUND_RULES.md](../GROUND_RULES.md)
