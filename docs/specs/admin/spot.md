# 어드민 번치 스팟 관리 서버·DB 계약

이슈 #283(등록·수정), #285(목록·상세·노출 중지), #286(성과 집계). 원문은 어드민 기능명세 9.4(ADMIN-04)이다.
BUNCH SPOT은 피드 광고 카드
([피드 광고](../feed/ads.md))다. 모든 API는 관리자 인증이 필요하다([관리자 인증](auth.md)).
성과를 모으는 앱 API는 [피드 광고](../feed/ads.md)에 있다.

## API

| 메서드·경로 | 용도 |
| --- | --- |
| `POST /api/v1/admin/spots` | 새 스팟을 임시 저장하거나 등록 |
| `PUT /api/v1/admin/spots/{spotId}` | 임시 저장 이어 쓰기·등록, 등록한 스팟 수정 |
| `GET /api/v1/admin/spots/{spotId}` | 상세 Drawer와 작성·수정 화면을 채울 값 |
| `GET /api/v1/admin/spots` | 목록 |
| `POST /api/v1/admin/spots/{spotId}/stop` | 노출 중지 |

`POST`·`PUT`은 `multipart/form-data`다. `spot` 파트(`application/json`, 필수)와 `photo` 파트(선택)를 보낸다.
폼 전체를 보내며, 보내지 않은 값은 비운다. 사진만은 보내지 않으면 저장한 것을 유지한다.

### spot 파트

| 필드 | 등록 | 제한 |
| --- | --- | --- |
| `mode` | 필수 | `DRAFT`(임시 저장), `REGISTER`(등록·수정) |
| `name` | 필수 | 장소명 15자 |
| `introduction` | 필수 | 한 줄 소개 20자 |
| `tags` | 선택 | 4개, 각 10자, 중복·빈 값 불가 |
| `place` | 필수 | `{provider, externalId, name, address}`. 화면의 장소 검색에서 고른 값([장소 입력](../place/search.md)) |
| `locationGuide` | 필수 | 위치 안내 25자 |
| `externalLink` | 선택 | 등록할 때 `https://`로 시작해야 한다. 2048자 |
| `startDate`, `endDate` | 필수 | `YYYY-MM-DD`(한국 시간). 종료일은 시작일 이후 |
| `removePhoto` | 선택 | 임시 저장한 사진을 지운다 |

글자 수는 앞뒤 공백을 뺀 grapheme 수다. 길이·태그 제한은 임시 저장에도 적용한다.

### 응답

`{id, status, name, introduction, tags, locationGuide, externalLink, place, startDate, endDate, photoUrl,
createdAt, updatedAt, changes, performance}`. `status`는 `DRAFT`, `SCHEDULED`, `LIVE`, `ENDED`다.
임시 저장은 비어 있는 값이 `null`이다.
`photoUrl`은 서명 URL(2시간)이며, 이전 방식의 광고는 저장된 주소 그대로다.

잘못된 값은 `COMMON_001/400`(`error.detail.field`), 없는 ID는 `RESOURCE_001/404`,
사진 저장 실패는 `PHOTO_007/503`이다.

## 사진

JPG·PNG 1장, 10MB 이하, 가로·세로 4096px 이하. 형식은 파일 내용으로 판단한다. 자르지 않으며,
EXIF 방향을 적용해 WebP로 변환해 저장한다(촬영 위치 등 부가 정보는 남지 않고, PNG의 투명한 부분은 흰색).
신규 키는 `spots/{uuid}/photo.webp`이며 기존 JPEG 키도 지원한다. 바꾸거나 지운 사진은 커밋 뒤에 삭제하고, 저장에 실패한 요청의 사진도 삭제한다.

## 임시 저장

- 값이나 사진이 하나라도 있어야 한다. 연결 링크 형식과 시작일이 지났는지는 검사하지 않는다.
- 앱이 읽는 `feed_advertisements`가 아니라 `spot_drafts`에 둔다. ID는 광고와 같은 순번이며 등록해도 유지한다.
- 등록할 때는 필수 값과 사진이 모두 있어야 한다.

## 노출 기간과 상태

- 시작일 00:00부터 종료일 23:59까지다. `ends_at`은 종료일 다음 날 00:00(그 시각은 포함하지 않음)이다.
- 등록하거나 시작일을 바꿀 때 시작일은 오늘 이후여야 한다. 바꾸지 않은 지난 시작일은 그대로 둘 수 있다.
- `ENDED`는 기간이 끝났거나 `active=false`, `SCHEDULED`는 시작 전, 나머지는 `LIVE`다.
- 앱의 후보 선택·단건 조회·콕은 `LIVE`인 광고만 허용한다.
- V67 이전의 광고는 기간이 없어 `active`인 동안 계속 노출한다. 수정할 때 필수 값과 기간을 채운다.

## 수정

- 등록한 스팟은 `DRAFT`로 되돌릴 수 없고, 사진은 바꿀 수만 있다.
- 노출 중인 스팟은 시작일을 바꿀 수 없다.
- 종료한 스팟도 수정할 수 있다. 중지한 스팟(`active=false`)은 수정해도 다시 노출하지 않는다.
- 바뀐 값마다 `spot_changes`에 한 줄을 남긴다(예: `한 줄 소개 ‘A’ → ‘B’`, `대표 사진 변경`).
  바뀐 것이 없으면 아무것도 쓰지 않는다. 상세의 `changes`는 `{changedAt, type, content}`이며 최근 것부터다.
  `type`은 `EDIT`뿐이다. 노출 중지는 이력에 쓰지 않는다.
- 개인 숨김과 콕한 장소는 수정해도 유지한다.

## 목록

`GET /api/v1/admin/spots?status=&searchField=&query=&sort=&page=&size=`

| 값 | 설명 |
| --- | --- |
| `status` | `ALL`(기본), `LIVE`, `SCHEDULED`, `DRAFT`, `ENDED` |
| `searchField` | `ALL`(기본, 장소명 또는 위치 안내), `NAME`, `LOCATION_GUIDE` |
| `query` | 부분 일치, 대소문자 무시, 50자 이하. 선택한 탭 안에서 찾는다 |
| `sort` | `LATEST`(기본), `OLDEST`. 등록한 시각이며 임시 저장은 처음 저장한 시각 |
| `page`, `size` | 기본 1, 20. `size`는 100 이하 |

응답은 `{items, totalCount, tabCounts, page, size}`다. `items`는
`{id, status, name, introduction, photoUrl, locationGuide, startDate, endDate, createdAt, kokBunches,
hiddenBunches}`이고 없는 값은 `null`이다. `kokBunches`, `hiddenBunches`는 임시 저장과 노출 예정이면 `null`이다.
`tabCounts`는 `{all, live, scheduled, draft, ended}`로 검색어와 관계없는 전체 건수다.

## 노출 중지

`POST /api/v1/admin/spots/{spotId}/stop`, 본문 없음, 성공하면 `data=null`이다.

- 노출 중이거나 노출 예정인 스팟을 중지한다. 「종료」는 중지할 수 없다(9.4.13 로직 4).
- `active=false`와 `stopped_at`을 남긴다. 앱의 후보·단건 조회·콕에서 바로 빠지고 다시 노출할 수 없다.
- 콕한 장소는 남는다.
- 종료한 스팟과 임시 저장은 `ADMIN_003/409`, 없는 ID는 `RESOURCE_001/404`다.

## 성과

상세의 `performance`는 임시 저장과 노출 예정이면 `null`이다(9.4.4 화면 3, 9.4.13 예외).

| 필드 | 설명 |
| --- | --- |
| `startDate`, `lastDate` | 센 첫날과 마지막 날. 마지막 날은 오늘이며, 종료·중지했으면 그날 |
| `elapsedDays` | 첫날을 1일로 센 경과일. 시작 전에 중지했으면 0, 기간이 없는 이전 광고는 `null` |
| `impressions`, `clicks` | 앱이 호출한 노출 수와 사진 클릭 수 |
| `dailyAverageImpressions` | 노출 ÷ 경과일, 정수 반올림. 경과일이 없거나 0이면 `null` |
| `kokBunches` | 이 스팟에서 콕한 장소가 남아 있는 번치 수 |
| `hiddenBunches` | 멤버가 이 번치를 보고 있을 때 카드를 숨긴 번치 수 |
| `kokRate`, `clickRate`, `hiddenRate` | 노출 대비 %. 소수 첫째 자리, 0.1% 미만은 둘째 자리. 노출 0이면 `null` |
| `aggregatedAt` | 집계한 시각. 첫 집계 전이면 `null`이고 수는 0 |

- 1시간마다 모든 스팟을 다시 센다(9.4.13 로직 1). 서버를 시작할 때도 한 번 센다.
  주기는 `admin.spot-metrics.interval-ms`(기본 3600000)이며 `async-job.worker.enabled=false`면 돌지 않는다.
- 콕을 빼면 다음 집계에서 줄어든다. 번치에 이미 있던 장소를 광고에서 다시 콕해도 새로 세지 않는다.
- 이 기능 전에 숨긴 기록과 소속 번치가 없는 회원의 숨김은 번치 수에 넣지 않는다.
- 천 단위 쉼표와 「-」 같은 표시는 화면에서 한다.

## 노출 순서

피드의 선택 방식은 바꾸지 않았다([피드 광고](../feed/ads.md)의 랜덤). 어드민 9.4.9의 「등록 순서대로 번갈아」와
피드 6.1.5의 「랜덤」이 달라 기획 확인이 필요하다.

## DB

`V67__bunch_spot.sql`: `feed_advertisements`에 `photo_asset_id`, `location_guide`, `starts_at`, `ends_at`을
추가하고 `photo_url`의 `NOT NULL`을 없앤다(둘 중 하나는 필수). `spot_drafts`, `spot_changes`를 만든다.
`V68__spot_stop.sql`: `feed_advertisements`에 `stopped_at`을 추가한다.
`V69__spot_metrics.sql`: `spot_counters`(노출·클릭 수), `spot_metrics`(집계 결과)를 만들고
`feed_advertisement_hides`에 `bunch_id`를 추가한다.
