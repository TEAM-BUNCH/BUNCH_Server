# 피드 광고 계약

#93, FEED-09·FEED-10, 승인된 시트 6.1.5~6을 구현한다.
[피드 접근](api.md), [장소 콕](../place/pins.md)을 재사용한다.
GET 피드 페이지·광고 간격·커서 계산은 #95가 소유한다. 간격과 순환은 #328(IMP-004)에서 바꿨다.

## 노출과 내부 조립 API

`AdvertisementService.selectForFeed(userId, bundleCount, slots, lastAdId, shownInFeed)`에서
bundleCount는 이번 페이지 번들 수(0..100. 한 페이지는 최대 50개에 방금 업로드된 번들이 앞에 더해진다), slots는 광고를 붙일 번들 뒤의
1-based 위치 목록(오름차순·중복 없음), lastAdId는 이전 실제 노출 광고 ID다.
B는 페이지·FOLLOWING/PUBLIC 경계를 넘는 누적 번들 수로 slots를 계산한다. 간격은 기본 4번들이며
`bunch.feed.advertisement-interval`(`BUNCH_FEED_ADVERTISEMENT_INTERVAL`)로 바꾼다.
반환 타입은 `com.bunch.feed.dto.AdvertisementBatchResponse`다.
`placements: List<AdvertisementPlacement>`, `lastAdId: Long?`, 저장할 선택 `picks`를 가진다.
각 `AdvertisementPlacement`는 `afterBundle: Int`와
`advertisement: AdvertisementResponse`다. 모든 DTO는 같은 feed.dto 패키지다.
광고가 없는 응답도 nullable batch가 아닌 빈 placements를 반환한다.
생략한 슬롯은 placements에 없으며 lastAdId는 마지막 실제 노출 ID를 유지한다.
광고는 번들 page size에 포함하지 않고 bundleCount=0이면 광고를 반환하지 않는다.
방금 업로드되어 맨 위에 보여준 우리 번치 번들([피드 API](api.md))도 번들 1개로 센다(6.1.5 로직 2).
새로고침하거나 앱을 다시 열어 그 번들이 빠지면 남은 번들로 처음부터 다시 센다.

매 호출 DB에서 노출 중인 광고(활성이고 노출 기간 안. 기간이 없는 광고는 활성이면 노출) 중
회원 개인 숨김을 제외한 후보를 새로 읽는다. 기간은 [어드민 번치 스팟](../admin/spot.md)이 정한다.
숨김은 장소 기준이다. 한 광고를 숨기면 같은 장소의 다른 광고도 그 회원에게 보이지 않고, 조회·콕·노출·클릭은 404다.
숨길 때의 장소(`provider`+`externalId`)를 숨김 행에 복사해 두고 그 값으로 비교한다. 운영자가 광고의 장소를 바꿔도
이미 숨긴 장소는 계속 숨겨지고, 광고가 옮겨 간 새 장소는 그 숨김 때문에 숨겨지지 않는다.
옮겨 간 새 장소를 같은 회원이 다시 숨기면 광고·장소 단위의 새 행이 저장되어 이전 장소의 숨김과 함께 남는다.
같은 광고·같은 장소를 다시 숨기는 요청은 행을 늘리지 않고 성공한다.

V79는 구버전이 숨김을 저장할 때 장소 두 값이 모두 비어 있으면 해당 광고 행을 `FOR SHARE`로 잠그고
장소를 복사한다. 하나만 빠지면 NOT NULL 위반이고, 없는 광고는 외래 키 오류로 거부한다.
두 버전 모두 숨기기 전에 회원과 광고 순으로 잠근다. 같은 회원·광고·장소의 중복은 V73 기본 키로 막는다.
구버전 슬롯은 광고 ID로만 조회하므로 같은 장소의 다른 광고가 보일 수 있고, 장소를 바꾼 광고는 계속 숨긴다.
전환·복구 중에는 광고 장소 변경을 피한다. 신버전으로 돌아오면 저장된 장소별로 다시 판단한다.
장소(`provider`+`externalId`)를 기준으로 고르므로 같은 장소의 광고가 여러 개여도 한 장소로 센다.
한 피드(커서를 이어받는 동안)에 같은 장소를 두 번 넣지 않는다. 후보를 다 쓰면 이후 슬롯은 생략한다.
남은 후보 중 이번 순환에서 아직 안 보여준 것을 먼저 고르고, 모든 후보를 보여준 뒤에 새 순환을 시작한다.
직전에 보여준 광고(새 피드는 지난 피드의 마지막 광고)는 피하되, 그것만 남으면 다시 보여준다.
「보여줬다」의 기준은 피드 응답에 담은 시점이다. `impressions` 호출과는 무관하다.
기록은 장소 기준이다. `feed_advertisement_views`(V72, V73에서 장소를 키로 바꿈)에 보여준 장소를 `provider`+`externalId`로
저장하므로, 운영자가 광고의 장소를 바꾸거나 광고를 삭제해도 이미 보여준 장소는 보인 것으로 남는다.
커서의 광고 ID(`lastAdId`, `shownAdIds`)는 요청 시점의 광고로 장소를 찾는다. 삭제돼 찾을 수 없는 ID는 장소로 세지 않고
건너뛰며, `lastAdId`를 찾을 수 없으면 지난 피드에서 마지막으로 보여준 장소를 직전 장소로 쓴다.
선택과 기록은 한 트랜잭션에서 회원 행 잠금 아래 한다(번들 조회의 읽기 전용 스냅샷 밖). 같은 회원의 새로고침이 동시에
오면 차례로 처리하므로, 마지막 남은 장소를 둘이 함께 고르거나 한쪽의 새 순환 시작이 다른 쪽의 기록을 지우지 않는다.
보여줄 수 있는 광고(노출 중이고 숨기지 않은 것)는 잠금 전에 읽는다. 그래서 숨기기와 정확히 같은 순간에 온
새로고침은 방금 숨긴 장소를 한 번 더 보여줄 수 있고, 다음 요청부터는 나오지 않는다.
다른 회원의 요청은 기다리지 않는다.
결과 캐시·고정 시퀀스가 없으므로 동일 페이지 재요청의 광고는 달라도 된다.
랜덤 선택은 후보 인덱스의 균등 난수이며 테스트는 제어한 난수로 검증한다.
운영 경량 JRE에서도 동작하도록 기본 난수 구현은 java.base의 `java.util.Random`을 사용한다.
선택적 `jdk.random` 모듈이 필요한 `RandomGenerator.getDefault()`에 의존하지 않는다.
선택한 장소들의 현재 번치 핀 상태는 G의 findForPlaces 배치 API로 조회한다.

광고 응답: `{id, name, introduction, locationGuide, photoUrl, tags, externalLink, place,
pinned, pinId, canPin, likeCount, likedByCurrentBunch}`, place는 `{provider, externalId, name, address}`다.
`locationGuide`(위치 안내)는 #283에서 추가했고 이전 광고는 null이다. 올린 사진의 `photoUrl`은 서명 URL이다.
외부 링크는 null이면 동작 없음. 소속 0개는 조회 가능하며 canPin=false다.
현재 ACTIVE 계정·가입 완료를 매 요청 검사한다.

## 앱 API

공통 JWT 인증과 `success / data / error`를 사용한다.

- `GET /api/v1/feed/advertisements/{advertisementId}`: 현재 노출 가능한 단일 광고.
  피드 카드의 기존 필드에 단건 조회만 `photoUrls: string[]`와 `description: string | null`을 추가한다(#358, 6.1.8).
  사진은 어드민 저장 순서로 1~4장이며 첫 URL은 `photoUrl`과 같다. 상세 소개는 줄바꿈을 유지하며 없으면 null이다.
  기존 광고도 대표 사진 한 장을 배열에 담는다. 한 줄 소개 `introduction`은 별도다.
- `PUT /api/v1/feed/advertisements/{advertisementId}/hide`: 본문 없이 개인 영구 숨김.
  회원→광고 행 순서로 잠그며 번치 잠금은 필요 없다.
  해제 API가 없고 중복·동시 호출도 200/data=null이다. 비활성 광고도 숨길 수 있다.
  같은 번치의 다른 멤버와 번치 전환에 영향을 주지 않는다.
  어드민의 숨김 번치 수를 세기 위해 숨길 때의 현재 번치를 함께 저장한다(#286).
- `POST /api/v1/feed/advertisements/{advertisementId}/impressions`: 카드가 화면에 보였을 때 호출한다(#286).
- `POST /api/v1/feed/advertisements/{advertisementId}/clicks`: 사진을 눌러 외부 링크를 열 때 호출한다.
  두 API는 본문 없이 200/data=null이며 호출마다 1회 센다. 외부 링크가 없는 광고의 클릭은 세지 않는다.
  보이지 않는 광고(노출 중이 아니거나 내가 숨긴 광고)는 `RESOURCE_001/404`다. 소속 0개도 호출할 수 있다.
  수치는 [어드민 번치 스팟](../admin/spot.md)이 집계한다. 「노출」로 볼 화면 기준은 앱과 정한다.
- `PUT`·`DELETE /api/v1/feed/advertisements/{advertisementId}/like`(#332): 본문 없이 좋아요를 누르고 취소한다.
  응답은 `{advertisementId, likeCount, likedByCurrentBunch}`다.
  현재 번치 명의이며 번치는 광고 하나에 한 번만 누를 수 있다. 같은 요청을 반복해도 200이고 한 번만 반영한다.
  현재 번치 멤버 누구나 다른 멤버가 누른 것도 취소할 수 있다.
  `likeCount`는 누른 번치 수이며 어느 번치가 보든 같다(차단·이용 제한으로 빼지 않는다).
  좋아요는 광고 단위다. 광고 선택·콕과 무관하고 알림을 보내지 않는다. 누른 회원은 저장하지 않는다.
  보이지 않는 광고는 `RESOURCE_001/404`, 소속 0개는 `BUNCH_010/409`,
  이용 제한 중인 현재 번치는 `BUNCH_012/403`이다. 인터셉터를 지난 뒤 현재 번치가 제한된 번치로 바뀌어도 막도록
  번치를 잠근 뒤 서비스에서 한 번 더 검사하며, 좋아요·취소·콕하기가 같은 잠금을 쓰므로 모두 적용된다(기능명세 5.2.6 로직 5).
  저장은 `feed_advertisement_likes`(V74)다.
- `PUT /api/v1/feed/advertisements/{advertisementId}/pin`: 본문 없이 실제 광고 장소를 콕.
  H가 회원→서버 현재 번치→실제 광고 행 순서로 잠근다.
  번치 잠금 뒤 refresh·현재 ACTIVE 소속을 재검사하고 광고 활성·개인 숨김을 검증한 뒤
  G의 실제 pinAdvertisement를 호출한다. G는 회원·번치 잠금에 재진입한다.
  임의 요청 장소 payload는 사용하지 않는다. 응답은 G의 KokResponse다.
- 콕 취소는 기존 `DELETE /api/v1/pinned-places/{pinId}`를 사용한다.

잘못된 ID·슬롯은 COMMON_001/400, 없는 광고·비활성/숨긴 광고 조회 및 콕은
RESOURCE_001/404, 미가입 AUTH_015/403, 비활성 계정 AUTH_001/401,
소속 0개 콕은 BUNCH_010/409다. 숨김은 소속 0개도 가능하다.

## DB 관리

V29에서 광고와 개인 숨김을 만든다. 등록·수정은 #283의 [어드민 번치 스팟](../admin/spot.md) API가 하며,
V67이 올린 사진·위치 안내·노출 기간을, V69가 노출·클릭 수와 집계 결과, 숨김의 번치를 추가했다. 아래 SQL은 그 전의 방식이다.
장소는 공용 PlaceDetails.of와 같은 provider·외부 ID·이름·주소 계약이다.
광고를 하드 삭제하면 개인 숨김은 CASCADE, 기존 핀의 광고 ID는 논리 참조로 남기고
장소 스냅샷은 보존한다. 평상시 운영은 active=false로 중단한다.
ID를 재사용하지 않는다. 같은 광고 내용 수정은 개인 숨김을 유지한다.

```sql
BEGIN;
INSERT INTO feed_advertisements
    (name, introduction, photo_url, tags, external_link,
     place_provider, place_external_id, place_name, place_address, active)
VALUES ('서울숲 공방', '함께 만드는 도자기', 'https://example.com/studio.jpg',
        '["최대 4인", "예약 가능"]'::jsonb, 'https://example.com/reserve',
        'kakao', 'studio-001', '서울숲 공방', '서울 성동구 예시로 1', true)
RETURNING id;
COMMIT;

-- 실제 ID를 바인딩한다. 신규 광고를 여러 행 추가해 풀을 운영한다.
UPDATE feed_advertisements
SET introduction = '새 소개', tags = '["예약 가능"]'::jsonb,
    external_link = NULL, updated_at = now()
WHERE id = :advertisement_id;

UPDATE feed_advertisements SET active = false, updated_at = now()
WHERE id = :advertisement_id;
```

provider는 trim/lowercase ASCII 1..32, 외부 ID는 trim 1..128 code point,
이름은 trim 1..200 grapheme, 주소는 null 또는 trim 후 비어 있지 않은 1..500 grapheme이다.
주소 없는 지역은 place.address=null로 조회·콕 스냅샷에 보존하며 앱은 주소 복사 시 장소명을 쓴다.
검색은 프론트가 담당한다. [#126 입력 계약](../place/search.md)에 따라
V36에서 place_address의 NOT NULL만 제거하고 빈 주소 금지 CHECK는 유지한다.
사진과 선택적 외부 링크는 http(s) 절대 URL이다. 태그는 JSON 문자열 배열이다.
운영 SQL 입력도 공용 길이 정책을 지킨다. DB는 기본 형식·빈 값·참조를 제약한다.

## 검증 범위

순수 선택 테스트는 후보 범위·소진·직전 제외·생략을 확률 없이 검증한다.
기본 인자를 사용하는 경로는 java.base만 허용한 별도 JVM에서 빈 후보·단일 후보·
복수 후보를 검증해 JDK와 운영 JRE의 모듈 차이를 회귀 검사한다.
실제 PostgreSQL/Redis 테스트는 DB 갱신 즉시 반영·개인 숨김 영속/동시 멱등·
현재 번치 핀 배치·소속 0개·서버 장소 사용·비활성/숨김 거부·V29를 검증한다.
순환·피드 내 중복 금지도 검증한다. 전체 GET 피드 간격·커서 통합은 B 후속이며 iOS/WebView 수동 확인은 별도다.
