# 003. Flyway 스키마 변경과 JPA 매핑 검증

accepted · dev 반영 2026-10-17 · 기록 2026-12-30

## 스키마 변경의 기준

같은 엔티티를 쓰더라도 DB마다 유일성 제약이 다르면 한 환경에서 거절한 중복 요청이 다른 환경에서는 저장될 수 있다.
PostgreSQL의 테이블·제약·인덱스 변경과 기존 데이터 이관은 버전이 있는 Flyway SQL로 관리한다.
이미 적용한 파일은 그대로 두고 수정이 필요하면 새 버전을 추가한다.

앱 기동 시 Flyway가 미적용 버전을 순서대로 실행하고 Hibernate가 `ddl-auto: validate`로 엔티티와 스키마의 매핑을 검사한다.
매핑이 맞지 않으면 기동에 실패한다. JPA가 테이블을 자동으로 고치지는 않는다.

## 기존 데이터가 있는 환경의 전환

| 전환 | SQL이 보장하는 동작 | PostgreSQL 통합 테스트 |
| --- | --- | --- |
| [V3 → V4](../../src/main/resources/db/migration/V4__remove_unused_member_emails.sql) | 계정과 소셜 식별자의 이메일 열만 삭제한다. | [기존 회원과 소셜 연결이 유지되는지 확인한다.](../../src/test/kotlin/com/bunch/member/application/SocialMemberRegistryIntegrationTest.kt) |
| [V4 → V5](../../src/main/resources/db/migration/V5__image_photo_foundation.sql) | 프로필 이미지를 공용 자산으로 이관하기 전에 기존 식별자와 URL의 짝을 검사한다. | [한쪽 값만 있거나 같은 식별자에 URL이 여러 개면 스키마 변경 전에 중단한다.](../../src/test/kotlin/com/bunch/image/ImageMigrationIntegrationTest.kt) |
| [V55 → V56](../../src/main/resources/db/migration/V56__photo_dimensions.sql) | 기존 사진의 가로·세로는 모두 미상으로 두고, 크기를 저장할 때는 두 값 모두 양수여야 한다. | [한쪽만 입력하거나 0을 넣으면 거절하고, 마이그레이션 재실행 시 추가 적용이 없는지 확인한다.](../../src/test/kotlin/com/bunch/photo/PhotoDimensionsMigrationIntegrationTest.kt) |

## JPA 자동 변경과의 동작 비교

초기 도입 당시 도구별 비교 기록은 남아 있지 않다.
엔티티에 맞춰 테이블을 자동 변경해도 기존 이미지 중 어느 URL을 보존할지는 매핑만으로 판단할 수 없다.
SQL에 이관 순서와 중단 조건을 명시하면 모든 환경에서 같은 기준을 적용할 수 있다.
대신 엔티티와 SQL을 함께 관리해야 하며, 매핑 검증만으로는 데이터 보존이나 모든 인덱스의 동작을 확인할 수 없다.

## 블루그린 전환 중 스키마가 보이는 시점

2026-12-30 [#356](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/356)에서 기동 시 대기 중인 마이그레이션을
한 트랜잭션으로 묶었다(`spring.flyway.group=true`). 파일마다 커밋하면 V73이 광고 숨김에 필수 열을 추가한 뒤
[V79](../../src/main/resources/db/migration/V79__legacy_advertisement_hides.sql)가 기존 요청의 누락 값을 채우기 전까지
V71 앱의 쓰기가 실패한다. 두 버전이 함께 반영돼야 이전 슬롯이 중간 스키마를 보지 않는다.

그룹 안에서 실패하면 변경 전체가 취소된다. 대신 DDL 잠금이 커밋까지 이어진다.
트랜잭션 밖에서 실행해야 하는 SQL이나 오래 걸리는 이관이 생기면 [배포 절차](../operations/deployment.md#v71-슬롯과-광고-숨김-호환)를 먼저 검토한다.
[회귀 테스트](../../src/test/kotlin/com/bunch/feed/AdvertisementPlaceHistoryMigrationIntegrationTest.kt)는 V79 실패 후 V71 쓰기와 재시도 시 데이터 보존을 검증한다.

## 이전 앱으로 되돌릴 수 있는 조건

[블루그린 배포](012-blue-green.md)에서는 후보 앱이 스키마를 바꾼 뒤에도 이전 앱이 같은 DB를 읽고 쓴다.
후보 기동에 실패해 요청을 이전 슬롯으로 돌려도 이미 적용된 SQL은 되돌아가지 않는다.
예를 들어 이전 앱이 조회하는 열을 후보가 삭제하면 트래픽을 복구해도 조회는 계속 실패한다.

열 삭제나 제약 강화가 이전 앱의 읽기·쓰기를 깨뜨리면 한 번에 전환하지 않는다.
새 구조를 먼저 추가하고 데이터를 이관한 다음, 이전 버전으로 복귀해도 옛 구조가 필요 없는 시점에 제거한다.
이 순서를 지킬 수 없다면 배포 전 마이그레이션 실행 시점과 복구 절차를 재검토한다.

## 근거

[#4](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/4)

[초기 구성](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/580cba61d63dbc38e8e9f4f5c6a4256884edd0ac) · [application.yml](../../src/main/resources/application.yml) · [migration](../../src/main/resources/db/migration/) · [GROUND_RULES.md](../GROUND_RULES.md)
