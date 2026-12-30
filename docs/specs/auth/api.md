# 로그인·온보딩 API 계약 — 이슈 #5

2026-10-17 사용자 합의. [인증](login.md)·[온보딩](onboarding.md)의 미정 항목 중
아래 항목을 확정한다. 요구사항의 확정과 구현·실제 앱 연동 완료는 별개다.

## 범위와 최소 구현

AUTH-01~06, USER-01~02, 번치 생성·초대·참여(상세 2.1~2.7)의 서버 기능을 구현한다.
기존 auth/member/global을 확장하고 bunch에 번치·소속·초대를 둔다.
번치·소속·초대·참여 알림은 기존 테이블을 매핑한 JPA 엔티티와 JpaRepository로 관리한다.
소속의 번치·회원 참조는 단방향 LAZY이며, 기존 부분 유일 인덱스·JSONB 재시도 기록을 유지한다.
일반 조회·변경은 JPA로 처리하고 충돌 회피·JSONB 키 검색만 native query를 사용한다.
기존 OIDC 검증·재사용 방지·소셜 식별자 유일성은 유지한다.
이메일을 요청·추출·저장하지 않으며 ID 토큰에 포함되어도 계정 처리에 사용하지 않는다.
계정은 제공자와 고유 ID로만 식별한다. 회원·소셜 식별자의 기존 이메일 컬럼은 V4에서 삭제한다.
새 의존성, 서버 단계별 초안, 범용 온보딩/멱등성 프레임워크, 이벤트 버스는 추가하지 않는다.

별도 범위: 앱 UI·권한·브리지·기기 보관 구현, 공개 웹/AASA, Feed/번치 Home 본문,
소속 관리·회원 탈퇴 API, APNs·기기 등록, 약관 관리 화면·기존 회원 재동의.
가입 중 계정 자동 파기·로그인 횟수 제한은 기존 미정 상태를 유지한다.

## 가입·세션·약관

- SignupStatus: IN_PROGRESS / COMPLETED. 신규·기존 프로필 없는 회원은 가입 중이다.
- AccountStatus: ACTIVE / SUSPENDED / WITHDRAWN. 이용 불가 계정은 인증·가입·번치 기능을 거부한다.
  상태를 변경하는 관리·탈퇴 API는 이번 범위가 아니다.
- 계정 Role은 ROLE_USER 하나만 유지하고 enum으로 표현한다. Bunch의 OWNER와 별개다.
- 로그인마다 UUID 세션을 만든다. access/refresh에 같은 sid를 넣고 모든 인증 요청에서
  해당 Redis 세션을 확인한다. sid 없는 기존 토큰은 재로그인이 필요하다.
  Redis 확인 장애는 503 AUTH_SESSION_UNAVAILABLE로 응답하며 세션 만료 401과 구분한다.
- access 7일, refresh 14일. refresh 성공 시 14일로 갱신하고 비교·교체는 원자 수행한다.
  기존 access는 같은 세션이 유효한 동안 자신의 만료까지 유효하다.
- 로그아웃은 현재 세션만 삭제한다. 삭제된 세션은 재발급이 복원할 수 없다.
  재차 로그아웃은 이미 인증 불가하므로 401이다. 다른 기기 세션은 유지한다.
- 가입 중 허용: 로그인/재발급, 본인 프로필·온보딩 조회, 약관 조회·동의, 닉네임 확인, 가입 완료, 로그아웃.
  나머지 제품 기능은 403 SIGNUP_INCOMPLETE로 거부한다.
- 필수 약관 enum: SERVICE / PRIVACY / AGE_OVER_14. 선택 분석 동의는 DEMOGRAPHICS.
  앱이 승인된 원문을 제공하고 서버는 현재 버전과 동의 이력·시각을 관리한다.
  실제 버전은 설정값으로 공급하며 테스트용 v1을 운영 약관 버전으로 간주하지 않는다.
- 필수 항목 3개를 모두 현재 버전으로 제출해야 하며, 선택 항목 DEMOGRAPHICS도 함께
  제출할 수 있다. 선택 미동의는 항목을 생략한다. 필수 누락·중복 종류·제출 항목의
  agreed:false는 400, 제출한 필수·선택 항목의 버전이 다르면 409다.
  동의 저장은 원자 처리하고 같은 버전 재요청은 이력을 중복 생성하지 않는다.
  가입 완료의 demographicsConsentVersion으로 같은 선택 동의를 다시 제출해도 기존 이력·시각을 유지한다.
- 이미 동의한 가입 중 사용자는 일반 재진입 시 프로필로 간다. 프로필의 명시적 뒤로가기는
  동의를 유지한 약관 화면 표시를 허용하고 재저장을 요구하지 않는다.
- 별도 선택 동의는 분석 목적·회원 탈퇴 시까지 보관을 안내한다. 미동의 상태의 연도/성별
  제출은 400이며 미입력·미동의는 가입을 막지 않는다. 인구통계는 다른 사용자에게 비공개다.
- Gender: FEMALE / MALE, 미선택은 null. 연도는 1930..(현재 서울 연도-14) 범위다(1.4.5). 프로필 수정도 같은 규칙을 쓴다.
  가입 완료는 필수 동의와 최종 닉네임 검증 후 프로필·상태·시각을 함께 저장한다.
  동일 회원의 가입 완료 재요청은 같은 프로필이면 기존 결과를 반환하며 다른 입력은 409다.

## 문자·이미지

닉네임·번치 이름·소개를 저장할 때의 금칙어 검사와 이름 사용 가능성의 additive `status`는
[공통 금칙어 검사 계약](../common/profanity.md)을 따른다. 기존 `normalizedValue`·`available`, 형식·중복·
권한 판단은 바꾸지 않으며 `available`은 `AVAILABLE`일 때만 true다. 최종 저장 거부는 HTTP 400
`COMMON_003`/`error.prohibited_word`와 `detail.fields`를 사용하고 단어 원문은 반환하지 않는다.

- 닉네임·번치 이름은 trim+NFC 후 1~12자, 한글·영문·숫자·ASCII 공백만 허용한다.
  NFC로 합쳐진 한글은 1자이며 남은 조합되지 않은 자모는 각각 1자(코드 포인트)로 센다.
  연속 자모를 하나의 grapheme로 합쳐 길이 제한을 우회하지 않는다.
  대소문자·내부 공백은 구분하며 조회·저장·요청 fingerprint에 같은 규칙을 쓴다.
  DB도 대소문자를 구분하는 유일성 제약을 둔다. 서버는 금지 문자를 임의 삭제하지 않는다.
- 소개는 `ProfileText.introduction`을 재사용해 앞뒤 공백·빈 줄 제거(trim) 후 1~50개 grapheme이며
  공백·줄바꿈만 있으면 거부한다. 모든 문자·이모지·내부 줄바꿈을 허용한다.
  소개 단계 「다음」에서 [사전 검증 API](#bunch-introduction-validation)를 호출하고,
  최종 생성(2.2.10)에서도 이름과 소개의 형식·금칙어를 다시 검사한다.
- CharacterType: TYPE_1 / TYPE_2 / TYPE_3 / TYPE_4. 생성 후 변경하지 않는다.
  이미지·분위기 이름은 앱 매핑이며 초기 Stage는 1이다. Stage·발행 개수는 저장하지 않는다.
- 앱은 JPEG/PNG/HEIC/WebP를 선택받아 정사각형 JPEG로 변환한다. 서버 wire는 JPEG만 받는다.
  파일 최대 5MiB, 가로·세로 각각 최대 1024, 정사각형. decode 전에 크기를 확인하고
  WebP로 재인코딩해 불필요한 EXIF 등 메타데이터를 제외한다.
- 비공개 R2에 신규 프로필을 `profiles/<UUID>/profile.webp` 한 객체로 저장한다. 기존 JPEG 키도 지원한다.
  `ImageAsset`에는 object key만 저장하고 기존 `profile_image_asset_id`·자산 ID·FK를 유지한다.
  R2 endpoint/bucket/credentials 환경변수 계약과 이전 순서는 [사진함 기반 계약](../photo/storage.md)과
  [R2 이미지 이전 문서](../../operations/image-migration.md)를 따른다. 사용자 입력 URL을 원격 다운로드하지 않는다.
- 응답의 `imageUrl`은 기존 필드명과 null 계약을 유지한다. 기존 유스케이스의 인증·소속·공개 범위를
  확인한 뒤 UTC 정시 기준 2시간 후 만료되는 signed GET URL을 생성하며, URL은 DB·멱등 재생 결과·이벤트에
  저장하지 않는다. 만료되면 같은 기존 조회 API를 다시 호출하고 별도 refresh API는 만들지 않는다.
  회원 사진은 가입 multipart 요청에서 최종 저장한다. 사진 검증/저장만 실패하면 null로 가입을 완료한다.
  필수 프로필 오류·요청 전체의 파싱/전송 실패는 가입을 완료하지 않는다.
- 번치 사진은 OWNER만 즉시 변경·초기화 가능하다. 새 파일 업로드→DB 반영→커밋 후 미참조 기존 자산·파일 삭제 순서다.
  DB 실패 시 새 파일 삭제를 시도하며 기존 파일·참조는 유지한다.
  다른 프로필·Photo·발행본의 FK 참조가 있으면 자산·파일을 유지한다.
  외부 파일 삭제 실패는 이미 완료한 DB 변경을 되돌리지 않는다.

## 생성·초대·참여

- Visibility: PUBLIC / PRIVATE. 생성 시 명시적으로 선택한다.
- MembershipRole: OWNER / CO_OWNER / MEMBER, MembershipStatus: ACTIVE / LEFT / REMOVED.
  같은 회원·번치의 ACTIVE 소속은 하나다. 다시 참여하면 새 소속을 만든다.
- 번치 생성+첫 OWNER+마지막 사용 시각은 한 트랜잭션이다. 가입·권한 부여 시각을 남긴다.
- 소속 한도 10개, 번치 정원 8명. 변경 작업은 회원 행→번치 행 순으로 잠그고 최종 시점에 확인한다.
- 서버 current/default 번치는 ACTIVE 소속의 `lastUsedAt DESC, membership.id DESC`로 계산한다.
  무효 소속은 제외하므로 최근의 다른 유효 소속으로 복귀하며, 없으면 `currentBunchId`와
  `defaultBunchId`는 `null`이다. `default`는 별도 저장 설정이 아니라 이 current 계산의
  호환 필드명이다. GET query로 현재 번치를 선택하거나 갱신하지 않는다.
- 초대 발급은 ACTIVE OWNER/CO_OWNER/MEMBER 모두 가능하다. 번치 잠금 아래 유효한 초대 하나를 재사용한다.
  만료/폐기면 기존 것을 폐기 표시하고 새로 발급한다. 최초 발급자 표시는 재공유해도 유지한다.
- 토큰은 SecureRandom 32바이트의 Base64URL, 보조 코드는 23456789ABCDEFGHJKLMNPQRSTUVWXYZ 중
  8자리다. 코드는 trim+대문자로 정규화한다. 충돌 시 재발급한다.
  링크와 코드는 같은 초대이며 7일 만료·폐기가 함께 적용된다. 보조 코드는 초대 화면/카드에 표시한다.
- Invitation 입력 하나에 전체 링크·토큰·코드를 허용한다. URL은 설정된 초대 기본 URL의
  origin/path만 허용하며 사용자가 준 URL을 서버에서 요청하지 않는다.
- 공개 카드는 번치 이름·소개·사진·보조 코드·유효한 발급자의 닉네임만 제공한다.
  정원·멤버 목록·내부 콘텐츠는 공개하지 않는다. 발급자가 비활성 계정/소속이면 From은 null이다.
- 인증 확인은 같은 카드와 InviteEligibility(AVAILABLE / ALREADY_MEMBER / FULL /
  LIMIT_EXCEEDED)를 반환한다. 수동·외부 링크 모두 10개 소속 상태에서도 카드 확인은 허용한다.
- 판단 순서: 초대 무효 → 이미 ACTIVE 소속 → 정원 8명 → 소속 10개.
  무효는 404로 통합하며 존재/만료/폐기를 구분하지 않는다.
- 참여는 가입 완료·초대·정원·소속 한도를 다시 확인하고 MEMBER 소속·최근 사용 시각·
  기존 멤버별 새 멤버 알림을 한 트랜잭션으로 저장한다. JoinOutcome: JOINED / ALREADY_MEMBER.
  이미 소속이면 200으로 반환하고 소속·알림을 중복 생성하지 않는다.
- 성공 참여 재시도는 초대 만료·폐기 이후에도 기존 성공 대상을 반환한다.
- 생성·참여 Idempotency-Key는 앱이 만든 UUID이며 회원+작업 단위로 해당 번치/소속에 보존한다.
  정규화 입력의 fingerprint를 비교하고 다른 입력은 409다. 참여 입력의 token/code/URL은
  같은 초대 ID로 비교한다. 성공 재생은 현재 유효성·정원 검사보다 먼저 한다.
  같은 결과의 ID는 유지하고 이름·사진은 현재 값을 반환한다. 새 참여는 새 키를 사용한다.
- 인증 확인/참여의 무효 입력은 회원별 10분 10회 실패까지 허용하고 이후 429.
  공개 조회는 원격 IP별 분당 60회. 설정으로 변경 가능하며 임의 X-Forwarded-For는 신뢰하지 않는다.
- 가입 완료와 자동 참여는 별도 요청/트랜잭션이다. 자동 참여 실패로 가입을 되돌리지 않는다.
  기기 초대는 최신 1개/24시간, 약관 뒤로가기 보존, 일반 로그아웃/참여 중단/완료/확정 실패 삭제,
  일시 장애 유지다. 자동 참여 확정 실패는 신규·기존 모두 시작 선택으로 이동한다.

## API

모든 응답은 기존 success/data/error envelope를 유지한다. 시간은 UTC ISO-8601이다.
인증 principal은 검증된 회원 ID이며, 공개로 명시하지 않은 API는 인증이 필요하다.

| 경로 | 요청 | data / 처리 |
| --- | --- | --- |
| POST /api/v1/auth/{apple,google,kakao}/login | 기존 idToken/nonce | 기존 accessToken/refreshToken, 독립 sid |
| POST /api/v1/auth/reissue | 기존 refreshToken | 같은 sid의 새 토큰 쌍 |
| POST /api/v1/auth/ws-token | 기존 access JWT·활성 세션·ACTIVE 회원 | 60초 WS 연결 토큰 token·expiresAt, no-store. [상세 계약](login.md#auth-ws-token) |
| POST /api/v1/auth/logout | access Bearer | null, 현재 세션 삭제 |
| GET /api/v1/members/me | 없음 | memberId, nickname, imageUrl, defaultBunch |
| PUT /api/v1/members/me/profile | multipart profile(JSON):nickname,imageAction,demographics?{birthYear?,gender?}; photo? | `GET /members/me`와 같은 본인 프로필([상세](#member-profile-edit)) |
| GET /api/v1/members/me/additional-info | 없음 | consented, birthYear, gender ([상세](#member-additional-info)) |
| PUT /api/v1/members/me/additional-info-consent | JSON agreed, version(동의할 때) | 처리 뒤 상태, GET과 같은 모양 ([상세](#member-additional-info)) |
| GET /api/v1/members/me/onboarding | 없음 | memberId, signupStatus, termsAccepted, defaultBunchId |
| GET /api/v1/auth/terms | 없음 | terms: [{type,version,required}] (현재 약관 버전 조회, 원문 없음) |
| POST /api/v1/auth/terms/agreements | agreements:[{type,version,agreed:true}] | null |
| GET /api/v1/members/nickname-availability?nickname= | nickname | normalizedValue,available,status |
| POST /api/v1/members/me/registration | multipart profile(JSON):nickname,birthYear?,gender?,demographicsConsentVersion?; photo? | memberId,signupStatus,nickname,imageUrl |
| GET /api/v1/bunches/name-availability?name= | name | normalizedValue,available,status |
| POST /api/v1/bunches/introduction-validation | JSON introduction:String, 인증·가입 완료 필수 | null, 소개 형식·금칙어 사전 검증, DB 쓰기·Idempotency-Key 없음 ([상세](#bunch-introduction-validation)) |
| POST /api/v1/bunches | JSON name,introduction,visibility,characterType + Idempotency-Key | id,name,characterType,imageUrl |
| PUT /api/v1/bunches/{id}/profile-image | multipart photo | id,name,characterType,imageUrl |
| DELETE /api/v1/bunches/{id}/profile-image | 없음 | 같은 번치 정보, imageUrl:null |
| GET /api/v1/bunches/{id}/members | 없음 | canonical `[{memberId,nickname,imageUrl,role}]`; INTERNAL/허용된 EXTERNAL의 ACTIVE 멤버([상세](#bunch-members)) |
| PUT /api/v1/bunches/{id}/last-used | 없음 | null |
| POST /api/v1/bunches/{id}/invitations | 없음 | url,code,expiresAt |
| GET /api/v1/invitations/{token} | 공개 | name,introduction,imageUrl,inviterNickname,code,characterType |
| POST /api/v1/invitations/verify | invitation | card,eligibility |
| POST /api/v1/invitations/join | invitation + Idempotency-Key | outcome,bunch(생성 응답과 동일) |

공개 초대 조회의 `data`와 초대 확인의 `data.card`는 같은 `InvitationCard`다.
`characterType`은 대상 번치의 `TYPE_1 | TYPE_2 | TYPE_3 | TYPE_4`를 반환하는 필수 필드이며
초대 확인 화면의 유형별 색상 표시에 사용한다. 기존 필드·인증·오류 동작은 유지한다.

온보딩 상태 조회는 `GET /api/v1/members/me/onboarding`만 제공한다. 기존
`/api/v1/auth/session` 경로는 alias로 유지하지 않으며 인증된 요청도 404다.

<a id="bunch-introduction-validation"></a>
### 번치 소개 사전 검증 — 2.2.6, 2.2.8 (2026-11-17 승인)

`POST /api/v1/bunches/introduction-validation`은 유효한 access JWT·활성 세션으로 인증한
가입 완료(`signupStatus: COMPLETED`) 회원의 소개를 검사한다.
`Content-Type: application/json`으로 필수 문자열 `{"introduction":"우리의 순간 📷\n함께 기록해요"}`를
보낸다. `Idempotency-Key`를 요구하지 않으며 DB 쓰기·초안 저장·번치 생성은 하지 않는다.

서버는 생성과 동일하게 앞뒤를 trim하고 빈 값·1~50 grapheme 여부를 검증한다.
모든 문자·이모지·내부 줄바꿈을 허용하며, 통과한 소개를 공통 금칙어 검사기로 검사한다.
성공은 HTTP 200이며 정규화된 입력이나 별도 검증 토큰을 반환하지 않는다.

```json
{"success":true,"data":null,"error":null}
```

| 실패 | HTTP / 오류 |
| --- | --- |
| 깨진 JSON·필수 introduction 문자열 누락/null·요청 형식 불일치 | 400 `COMMON_002 / error.invalid_json` (`INVALID_JSON`), 기존 JSON 처리 규칙 |
| trim 후 빈 값·공백/줄바꿈만 입력·1~50 grapheme 길이 위반 | 400 `COMMON_001 / error.invalid_input` (`INVALID_INPUT`) |
| 소개 금칙어 | 400 `COMMON_003 / error.prohibited_word`, `detail.fields:["introduction"]` |
| 미인증·유효하지 않은 access JWT/세션 | 401 `AUTH_001 / error.unauthorized` |
| 가입 미완료 | 403 `AUTH_015 / error.signup_incomplete` (`SIGNUP_INCOMPLETE`) |

실패도 기존 envelope를 사용한다. 금칙어 응답은 아래와 같으며 적발 단어를 응답·로그에 남기지 않는다.

```json
{"success":false,"data":null,"error":{"code":"COMMON_003","message":"error.prohibited_word","detail":{"fields":["introduction"]}}}
```

프런트엔드는 2.2.6/2.2.8의 「다음」에 이 API 호출을 연결해야 한다. 다음을 누를 때의 최신
소개를 보내고, 응답이 해당 요청과 정확히 같은 현재 최신 입력에 대한 성공일 때만 분위기 단계로
이동한다. 이전 입력의 성공·실패 응답은 현재 입력의 이동·오류 표시에 적용하지 않는다.
금칙어 응답이면 현재 단계에 머물며 빨간색 「사용할 수 없는 단어가 포함되어 있어요」를 표시하고,
소개를 수정하면 문구를 지운다. 검사 중·네트워크/서버 오류·기타 검증 오류에는 이동하지 않고
입력을 유지하며 재시도를 허용한다. 소개의 debounce·글자마다 실시간 검사는 요구하지 않는다.
프런트엔드 API 호출·화면 동작은 연동이 필요하며 이 문서는 UI 구현 완료를 주장하지 않는다.

사전 검증은 저장 승인이 아니다. 2.2.10 최종 생성은 사전 검증 우회·이후 입력 변경에도
이름과 소개의 형식·금칙어를 다시 검사하며 기존 생성 멱등 재시도 계약은 유지한다.

검증 기준: HTTP 200 null envelope, trim·grapheme 경계·모든 문자/내부 줄바꿈, JSON 오류와
내용 오류 구분, introduction 필드 금칙어 오류·단어 비노출, 미인증·가입 미완료,
DB 무변경·요청 키 없이 성공, 최종 생성 재검사를 확인한다. 최신 입력과 응답 일치·빨간 문구·
수정 시 해제·검사 중/오류 시 이동 금지·재시도는 실제 iOS/WebView 수동 검증과 구분한다.

<a id="member-profile"></a>
### 본인 프로필 조회 — 이슈 #11 (2026-10-18 추가)

`GET /api/v1/members/me`는 유효한 access JWT와 활성 Redis 세션으로 인증한 본인의
저장된 프로필만 조회한다. 회원 ID를 요청으로 받지 않으며 다른 회원의 프로필은 조회할 수 없다.
가입 중인 ACTIVE 계정도 200으로 조회할 수 있고 약관 동의·가입 완료를 요구하지 않는다.
온보딩 조회의 응답·도착지 판정 계약은 그대로 유지한다.
가입 상태는 `/me/onboarding`의 `signupStatus`로 판단하며 본인 프로필 응답에는 중복 포함하지 않는다.

| data 필드 | 타입·null 계약 |
| --- | --- |
| memberId | Long, 인증된 본인 ID |
| nickname | String 또는 null. 가입 완료 전 미저장 상태는 null |
| imageUrl | String 또는 null. 권한 확인 뒤 UTC 정시 기준 2시간 후 만료되는 signed profile URL을 생성하며, 미등록·사진 저장 실패·기본 이미지이면 null이고 앱이 기본 프로필을 표시 |
| defaultBunch | 기존 BunchResponse 형식의 {id,name,characterType,imageUrl} 또는 null |

`defaultBunch`는 가입 완료 회원의 서버 current 번치를 기존 `BunchResponse`로 보여주는
호환 필드다. ACTIVE 소속 중 `lastUsedAt DESC, membership.id DESC`로 선택하며 별도 기본 번치
설정을 저장하지 않는다. 가입 중이거나 유효한 소속이 없으면 null이다. 나가거나 내보내진 소속은
제외하고 번치가 삭제되면 다른 유효 소속으로 복귀한다. 번치 기본 이미지는 imageUrl:null이다.

사용자의 명시적 current 전환은 `PUT /api/v1/bunches/{id}/last-used`다. 번치 생성·참여의 성공
처리와 create/join 성공 replay(`ALREADY_MEMBER` 결과 포함)는 기존 최근 사용(`lastUsedAt`) 갱신을
유지한다. 홈·소셜 GET과 알림 open은 갱신하지 않는다. 이탈 시에는 남은 ACTIVE 소속의 정렬로
fallback한다.

null 필드도 JSON에 포함하며 임시 입력이나 기본값을 만들어 반환하지 않는다. 위 여섯 필드만
반환하고 사진 object key·약관·소셜 식별자·내부 계정 정보는 포함하지 않는다.
미인증·잘못된/만료된 access JWT·유효하지 않은 세션은 기존 401 `AUTH_001`이다.
회원이 없거나 SUSPENDED/WITHDRAWN이면 온보딩 조회와 동일하게 현재 세션을 해제하고
401 `AUTH_001`로 응답한다. 실패 응답은 `success:false`, `data:null`인 기존 오류 형식이다.
Redis 세션 확인 장애는 기존 503 `AUTH_018`을 유지한다. 스키마·가입 저장 계약은 변경하지 않는다.

검증 기준: 실제 PostgreSQL·Redis와 JWT 인증을 거쳐 프로필과 기본 번치의 본인 조회 제한,
signupStatus 제외·가입 중/완료 상태의 null 필드·기본 번치 표시 정보·최근 사용/동률 순서·무효 소속/삭제 시 복귀,
미인증·잘못된 토큰·refresh 토큰·해제된 세션,
없는 회원·정지·탈퇴 계정의 401과 세션 해제를 확인하고 기존 온보딩 테스트를 유지한다.

<a id="member-profile-edit"></a>
### 본인 프로필 수정 — 이슈 #108

기준은 마이 기능명세서 7.2.1~7.2.7이다. `PUT /api/v1/members/me/profile`은 multipart로
`profile` JSON(`nickname`, `imageAction`, 선택 `demographics`)과 선택 `photo`를 받는다.
`Idempotency-Key` 헤더는 받지 않는다(보내도 무시한다). 화면의 최종 상태를 보내며 성공하면
`GET /members/me`와 같은 본인 프로필을 반환한다. 번치 소속이 없어도 수정할 수 있다.

| 필드 | 규칙 |
| --- | --- |
| nickname | 가입과 같은 규칙(앞뒤 공백 제거, NFC, 1~12자, 한글·영문·숫자·공백). 다른 회원과 중복이면 409 `USER_002`. 본인의 현재 닉네임은 허용 |
| imageAction | `KEEP`(유지)·`RESET`(기본 이미지)·`REPLACE`(photo 필수). KEEP/RESET에 photo가 있거나 REPLACE에 photo가 없거나 비어 있으면 400 |
| demographics | 선택 객체 `{ birthYear, gender }`. 없으면(또는 `null`) 저장된 값을 바꾸지 않는다. 있으면 두 값을 모두 그 값으로 바꾸고, `null`인 값은 지운다. 추가 개인정보 동의 상태에서만 받는다 |
| demographics.birthYear | 정수. 가입과 같은 규칙으로 1930~(올해−14)년(한국 시간)이고 벗어나면 400 `COMMON_001`. 숫자가 아닌 값은 400 `COMMON_002` |
| demographics.gender | `FEMALE`·`MALE`·`null`. 다른 값은 400 `COMMON_002` |

- 출생연도·성별은 추가 개인정보 수집·이용에 동의한 사람만 고칠 수 있다(7.2.1, 7.2.6). 앱은 동의 상태를
  [조회 API](#member-additional-info)로 읽어 영역을 보여줄 때만 `demographics`를 보낸다. 동의하지 않았거나 철회한
  회원이 `demographics`를 보내면 값이 비어 있어도 403 `AUTH_002`로 거부하고 닉네임·사진도 바꾸지 않는다.
  동의 상태는 회원 행을 잠근 안에서 읽으므로 다른 기기에서 철회한 직후의 저장도 거부된다(7.2.6 예외).
- 값은 `demographics`로만 바뀐다. 이전 앱이 `birthYear`·`gender`를 최상위에 보내면 무시하고 저장된 값을
  바꾸지 않는다. 응답은 이전과 같은 본인 프로필이며 출생연도·성별을 포함하지 않는다(현재 값은 조회 API로 읽는다).
  가입 때 입력은 가입 API(`/me/registration`), 동의의 켜기·끄기와 철회 때의 삭제는
  [추가 개인정보 동의 API](#member-additional-info)로 한다(7.4.5).
- 출생연도 범위 검증은 가입과 프로필 수정이 한 곳(`BirthYearRule`)을 쓴다. 가입 API의 허용 범위는 1950년부터였으나
  명세(1.4.5)에 맞춰 1930년부터로 넓혔고, 범위가 넓어지는 방향이라 기존 가입자에게 영향이 없다.
- 사진 저장이 실패하면 어떤 값도 바꾸지 않고 전체 실패(503 `IMAGE_001`)로 처리한다(7.2.7).
  업로드는 트랜잭션 밖에서 하고, DB 반영에 실패하면 새 파일을 지운다. 이전 파일은 커밋 뒤에만 지운다.
- 요청 키와 fingerprint는 저장하지 않는다. 요청이 값을 덮어쓰는 최종 상태라 같은 요청을 다시 받아도
  결과가 같고(7.2.7 로직 2), 회원당 마지막 키 하나만 기억하는 방식으로는 이전 요청의 재시도를 막지 못한다.
  사진 교체(`REPLACE`)를 재시도하면 업로드가 한 번 더 일어나지만, 먼저 올린 파일은 이전 파일로 취급되어
  커밋 뒤에 지워진다. 오래된 요청이 뒤늦게 도착하면 그 내용으로 덮어쓰며 이 API는 이를 막지 않는다.
- 가입 미완료는 403 `AUTH_015`, 정지·탈퇴 계정은 401 `AUTH_001`이다.
- 닉네임 스냅샷: 이미 만들어진 알림 문구는 바꾸지 않고, 멤버 목록·소셜 프로필처럼 회원을
  조회해 보여주는 곳은 새 닉네임을 보여준다(7.2.5).

검증 기준: 실제 PostgreSQL·Redis로 닉네임 규칙·중복·동시 경합, `demographics`의 변경·삭제·미전송 유지와 동의하지 않은·철회한 회원의 403, 범위 경계와 잘못된 값, 철회와 수정의 동시 요청, 최상위 `birthYear`·`gender`를 보내도 저장된 값이 바뀌지
않음과 응답에 없음, imageAction 세 경우와 photo 불일치, 업로드 실패·DB 실패 시 롤백과 파일 정리, 같은 요청 재시도의 같은 결과와
이전 파일 정리, 가입 미완료·정지·탈퇴, 멤버 목록·기존 알림 문구와 HTTP 계약(파트 누락, 잘못된 JSON/enum, 401,
요청 키 헤더를 보내도 정상 처리)을 확인한다.

<a id="member-additional-info"></a>
### 추가 개인정보 수집·이용 동의 — 이슈 #157

기준은 마이 기능명세서 7.4.4, 7.4.5이다. 선택 동의 DEMOGRAPHICS(출생연도·성별)를 가입 뒤에도 켜고 끈다.
두 API 모두 가입을 마친 활성 회원만 쓸 수 있고, `Idempotency-Key` 헤더는 받지 않는다.

| 경로 | 요청 | data |
| --- | --- | --- |
| GET /api/v1/members/me/additional-info | 없음 | `consented`, `birthYear`, `gender` |
| PUT /api/v1/members/me/additional-info-consent | JSON `agreed`(필수), `version`(동의할 때 필수) | 처리 뒤 상태. GET과 같은 모양 |

- 동의 상태는 화면에 들어올 때마다 GET으로 읽는다(7.4.4 로직 1, 7.2.6 로직 4). 동의하지 않았거나 철회했으면
  `consented=false`이고 `birthYear`·`gender`는 null이다.
- `agreed=true`는 동의한다. `version`은 `GET /auth/terms`의 DEMOGRAPHICS 현재 버전과 같아야 하며 다르면 409
  `AUTH_016`, 없거나 공백이면 400이다. 가입 때 동의하지 않은 사람도 여기서 동의할 수 있다(7.4.5 로직 3).
- `agreed=false`는 철회한다. `version`은 필요하지 않고 보내도 무시한다. 철회하면 같은 트랜잭션에서
  `members.birth_year`·`gender`를 지운다. 다시 동의해도 지운 값은 돌아오지 않는다(7.4.5 로직 2).
- 요청은 바꾸려는 상태를 말한다. 이미 그 상태이면 아무것도 쓰지 않고 현재 상태를 돌려준다. 같은 요청을
  두 번 받아도 한 번만 처리하며(7.4.5 로직 4) 가입한 적 없는 선택 동의의 철회도 성공이다.
- 동의·철회마다 `member_consents`에 한 행을 남긴다(동의 여부 `agreed`, 버전, 일시. 7.4.5 로직 1, 1.3.4 로직 1).
  현재 상태는 가장 최근 행의 `agreed`이며 버전은 보지 않는다. 철회 행의 버전은 철회한 동의의 버전이다.
  필수 약관(SERVICE·PRIVACY·AGE_OVER_14)은 이전처럼 버전마다 한 행만 허용한다.
- 회원 행을 잠근 뒤 처리해서 같은 회원의 동의·철회 요청이 겹쳐도 차례대로 처리된다.
- 탈퇴하면 이력 행도 계정의 다른 삭제와 함께 지운다(기획 결정, 명세 7.6.4·7.6.1 반영 예정). 회원 행은 남기 때문에
  이력은 탈퇴 처리가 직접 지운다. 출생연도·성별도 탈퇴 때 지워진다(7.6.4).
- 오류: 400 `COMMON_001`(`agreed` 누락, 동의에서 `version` 누락), 400 `COMMON_002`(깨진 JSON·형식 불일치),
  401 `AUTH_001`, 403 `AUTH_015`(가입 미완료), 409 `AUTH_016`(버전 불일치), 503 `AUTH_017`(약관 버전 미설정).
- 스키마: `V45`가 `member_consents.agreed`를 추가하고(기존 행은 동의로 채움) 유일 제약을 필수 약관에만
  적용하는 부분 인덱스로 바꾼다.

검증 기준: 실제 PostgreSQL로 동의·철회·재동의의 이력과 값 삭제, 같은 요청의 반복과 동시 요청, 버전 불일치,
가입 미완료·탈퇴 계정, 마이그레이션 전 행의 보존과 반복 적용, HTTP 계약(401, 400 두 종류, 409, 403)을 확인한다.

<a id="bunch-members"></a>
### 번치 멤버 목록 조회 — 이슈 #43

`GET /api/v1/bunches/{id}/members`는 [홈·프로필 계약](../bunch/home.md)의 canonical
멤버 목록이다. 사진함·번들 만들기의 멤버별 필터 칩(사진함 3.1.2, 번들 만들기 4.1.1),
번들 참여 멤버 추가(4.3.2), 멤버 관리(5.6.1)가 내부 범위에서 함께 쓴다. 대상이 서버 current의
ACTIVE 소속이면 `INTERNAL`, 그 외는 동일한 외부 접근 flag 정책을 적용하며, 허용된 경우에만
대상의 ACTIVE 멤버 배열을 직접 반환한다. 별도 외부 멤버 조회 경로나 wrapper는 없다.

| data 항목 | 타입·null 계약 |
| --- | --- |
| memberId | Long |
| nickname | String 또는 null. 가입 완료 멤버는 항상 있다 |
| imageUrl | String 또는 null. 기존 멤버 조회 권한 확인 뒤 UTC 정시 기준 2시간 후 만료되는 signed profile URL을 생성하며, 미등록이면 null이고 앱이 기본 이미지를 표시 |
| role | `OWNER`(메인 관리자) / `CO_OWNER`(공동 관리자) / `MEMBER` |

- 활성 멤버만 포함한다. 나가기·내보내짐으로 소속이 끝난 멤버와 탈퇴·정지 계정은 제외한다(3.1.2).
  사진이 없는 멤버도 포함하고, 나갔다가 다시 참여한 멤버는 한 번만 나온다.
- 정렬: OWNER→CO_OWNER→MEMBER, 같은 역할 안에서는 닉네임 오름차순·소속 ID 오름차순이다(5.6.1 로직 1).
  닉네임은 DB 문자 코드 순서(`COLLATE "C"`)라 한글끼리는 가나다순이고 영문·숫자가 한글보다 앞에 온다.
- 번치당 최대 8명이라 페이지가 없다. 출생연도·성별·계정 상태 등 다른 개인 정보는 내려주지 않는다(5.10.8 로직 2).
- 오류: 미인증 401 `AUTH_001`, 가입 미완료 403 `AUTH_015`, 현재/외부 접근 flag가 허용하지 않는
  조회 403 `AUTH_002`, 양방향 차단 404 `BUNCH_009`, 대상 번치 없음 404 `BUNCH_014`, 본인 소유의 미확인·미만료
  AccessNotice 선행 409 `BUNCH_008`(`noticeId`, `reason`).

검증 기준: 실제 PostgreSQL·JWT 인증을 거쳐 정렬(메인 관리자 우선, 닉네임순), 프로필 이미지 null,
나간·내보내진·탈퇴 멤버 제외, 재참여 1회 표시, 다른 번치 멤버 미포함, 비멤버·가입 미완료·없는 번치·토큰 없음을 확인한다.

오류는 ErrorCode enum을 확장한다: 입력400, 미인증/이용불가401, 가입미완료/권한403,
무효초대404, 이름중복/필수동의버전/이미가입완료다른입력/정원/소속한도/요청키충돌409,
요청제한429, 외부사진실패503. 서버 message key와 앱 안내 문구를 구분한다.

## 검증·배포 조건

실제 PostgreSQL/Redis에서 OIDC 회귀·세션 독립/회전/로그아웃 경합, 약관·가입 재개·닉네임
경합·사진 실패, 생성 롤백·동시 초대 발급·코드·정원/소속 한도·요청 재시도·알림 중복을 검증한다.
기존 Flyway는 수정하지 않으며 새 마이그레이션+JPA validate+전체 clean build가 필요하다.
사진 외부 호출은 로컬 R2 stub으로 PUT·보상 삭제·서명 TTL을 검증하고 실제 R2/iOS 연동은 별도 수동 검증 대상으로 둔다.
실제 약관 원문/버전, R2 환경변수(`R2_ENDPOINT`, `R2_BUCKET`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`),
초대 도메인·앱 이미지 매핑이 준비되어야 앱 연동 가능하다.

정리 계획: 인증의 단일 refresh 구현만 세션 단위로 교체하고 기존 검증기를 재사용한다.
기존 테스트로 OIDC·회원 유일성·응답 계약을 보호한 뒤 동작 변경 테스트를 교체/추가한다.
관련 없는 패키지 정리·의존성 변경은 하지 않는다.

역할·버전·활동기록의 #47 변경은 [역할 계약](../bunch/roles.md)을 함께 따른다.
