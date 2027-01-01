# 서버 기능 명세

[기능명세서](https://docs.google.com/spreadsheets/d/1ScziF7WoYLHRiC_UYJBkKsi0jL6KKQJD2TNDzW1QGfU/edit?gid=0#gid=0)의 **No. 구간**을 찾거나 **기능 ID**로 검색한 뒤 해당 서버 계약을 연다.
예를 들어 사진 올리기 3.2.2는 PHOTO-01·02·03에 걸친다. PHOTO-04는 사진 목록과 날짜 수정에 모두 쓰인다.
기능 ID만으로 한 문서를 지정하지 않는다.

## 기획 항목에서 서버 계약 찾기

2026-12-30에 기능 탭 7개의 E~G열(No.·세부기능·기능 ID)을 대조했다.
총 286개 번호를 아래 구간으로 묶었다. 표는 관련 문서를 찾는 색인이다. 묶인 ID는 해당 구간에 등장하는 값이며, 화면 전체의 구현이나 출시를 보증하지 않는다.
[PRD의 출처 우선순위](../PRD.md#문서-기준출처-우선순위)와 승인된 보완 정책을 먼저 확인한다.


### 로그인/온보딩

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 1.1–1.5 | 로그인·가입·약관·초대 보관 | AUTH-01, AUTH-02, AUTH-03, AUTH-04, AUTH-05, AUTH-06, BUNCH-05, NOTI-03, PHOTO-09, USER-01, USER-02 | [로그인·가입](auth/login.md) · [인증·온보딩 API](auth/api.md) |
| 1.6 | 제한 회원의 로그인과 접근 범위 | USER-06, USER-07, USER-08, USER-09 | [로그인·가입](auth/login.md) · [신고 처리·이용 제한](admin/report-action.md) |
| 2.1–2.7 | 번치 시작·생성·초대·참여 | AUTH-03, AUTH-05, BUNCH-01, BUNCH-02, BUNCH-05, BUNCH-06, BUNCH-08, MEMBER-01, MEMBER-02, MEMBER-03, MEMBER-04, MEMBER-05, MEMBER-06 | [번치 생성·초대](auth/onboarding.md) · [인증·온보딩 API](auth/api.md) |

### 사진함/번들 만들기

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 3.1 | 사진함 목록과 날짜 미확인 영역 | PHOTO-01, PHOTO-03, PHOTO-04, BUNCH-06 | [목록](photo/list.md) · [상세·날짜 미확인](photo/detail.md) |
| 3.2 | 사진 전송과 완료 판정 | PHOTO-01, PHOTO-02, PHOTO-03, PHOTO-09 | [업로드·중복](photo/upload.md) · [전송 API](photo/upload-api.md) · [자산·영속성](photo/storage.md) |
| 3.3 | 선택한 사진으로 번들 만들기·삭제 | PHOTO-05, PHOTO-06, PHOTO-07, DRAFT-01 | [생성·편집·발행](bundle/lifecycle.md) · [삭제](photo/deletion.md) |
| 3.4 | 촬영 날짜 수정 | PHOTO-04 | [날짜 변경](photo/date.md) |
| 3.5–3.6 | 상세 조회와 이탈한 멤버의 사진 | PHOTO-05, PHOTO-07 | [상세·날짜 미확인](photo/detail.md) · [이탈·재참여](bunch/exit.md) |
| 4.1 | 초안 생성과 참여자 선택 | DRAFT-01, DRAFT-15, GROUP-02, GROUP-04 | [생성·편집·발행](bundle/lifecycle.md) · [REST·STOMP](bundle/api.md) |
| 4.2 | 추천 목록과 재계산 | GROUP-01, GROUP-02, GROUP-03, GROUP-05 | [추천 번들](recommendation/bundles.md) · [조합 규칙](recommendation/combination.md) · [원문 대조](recommendation/traceability.md) · [권한·날짜 갱신](bundle/refresh.md) |
| 4.3.1–4.3.9 | 공동 편집·사진·코멘트·공개 범위 | DRAFT-02, DRAFT-03, DRAFT-04, DRAFT-05, DRAFT-06, DRAFT-07, DRAFT-14, DRAFT-15 | [생성·편집·발행](bundle/lifecycle.md) · [REST·STOMP](bundle/api.md) · [제목 병합](bundle/title.md) · [사진 순서](bundle/photo-order.md) |
| 4.3.10–4.3.12 | 위치·날짜·발행 | DRAFT-17, DRAFT-18, BUNDLE-01 | [장소](bundle/locations.md) · [검색 결과 입력](place/search.md) · [REST·STOMP](bundle/api.md) |
| 4.3.13–4.3.14 | 편집 신호와 동기화 | DRAFT-08, DRAFT-09, DRAFT-10, DRAFT-12 | [편집 상태](bundle/presence.md) · [권한·날짜 갱신](bundle/refresh.md) |
| 4.3.15–4.3.17 | 노크 | DRAFT-19, NOTI-01, NOTI-02 | [노크 API·알림 이동](bundle/knocks.md) · [푸시](notification/push.md) |

### 번치 (메인/상세)

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 5.1–5.2 | 홈·전환·제한된 번치 | BUNCH-02, BUNCH-03, BUNCH-04, BUNCH-05, BUNCH-06, BUNCH-07, BUNCH-08, BUNCH-10, NOTI-01, FEED-03, DRAFT-01, DRAFT-11 | [공통 정책·원문 대조](bunch/policy.md) · [홈·전환·프로필](bunch/home.md) · [신고 처리·이용 제한](admin/report-action.md) |
| 5.3–5.5 | 초안·메뉴·프로필 | DRAFT-11, DRAFT-13, BUNCH-07, BUNCH-08, FEED-06 | [생성·편집·발행](bundle/lifecycle.md) · [홈·전환·프로필](bunch/home.md) · [역할·활동 단계](bunch/roles.md) |
| 5.6–5.9 | 멤버 관리·차단·이탈·삭제 | MEMBER-01, MEMBER-07, MEMBER-08, MEMBER-09, MEMBER-10, MEMBER-11, FEED-08, BUNCH-05, BUNCH-09, NOTI-02 | [역할·활동 단계](bunch/roles.md) · [검색·팔로우·차단](bunch/social.md) · [이탈·재참여](bunch/exit.md) · [번치 삭제](bunch/deletion.md) |
| 5.10–5.11 | 다른 번치와 팔로우 | FEED-02, FEED-03, FEED-07, FEED-08 | [검색·팔로우·차단](bunch/social.md) · [참여 멤버 프로필](member/social-profile.md) |
| 5.12 | 알림함·이동·종류 | NOTI-01, NOTI-02, NOTI-04 | [알림함](notification/inbox.md) · [알림 API](notification/api.md) · [저장·합산](notification/storage.md) · [기기·푸시](notification/push.md) |

### 피드

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 6.1 | 피드·헤더·광고 | FEED-01, FEED-04, FEED-06, FEED-09, FEED-12, NOTI-01 | [노출·접근](feed/access.md) · [피드 API](feed/api.md) · [광고](feed/ads.md) · [검색·팔로우·차단](bunch/social.md) · [알림함](notification/inbox.md) |
| 6.2 | 발행본 상세와 상호작용 | BUNDLE-03, BUNDLE-04, BUNDLE-05, FEED-02, FEED-04, FEED-05, FEED-07, DRAFT-06, DRAFT-07, DRAFT-14 | [발행본 수정](bundle/published.md) · [좋아요](feed/likes.md) · [댓글·답글](feed/comments.md) · [신고 접수](feed/reports.md) · [참여 멤버 프로필](member/social-profile.md) |
| 6.3 | 피드에서 장소 저장 | FEED-02, FEED-10, FEED-11 | [장소 콕](place/pins.md) |
| 6.4 | 번치 검색·추천 | FEED-03, FEED-12 | [검색·팔로우·차단](bunch/social.md) |
| 6.5 | 사진 공유 | BUNDLE-06 | 앱 공유 화면. 서버 제공 범위는 [발행본 상세](bundle/published.md)의 이미지 조회 참조 |

### 마이

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 7.1–7.2 | 본인 프로필 조회·수정 | USER-03 | [인증·온보딩 API](auth/api.md) · [금칙어](common/profanity.md) |
| 7.3 | 푸시 수신 설정 | NOTI-03 | [기기·푸시](notification/push.md) |
| 7.4–7.5 | 약관·추가 동의·문의·로그아웃 | AUTH-04, USER-02, USER-06, USER-08 | [인증·온보딩 API](auth/api.md) · [로그인·가입](auth/login.md) |
| 7.6 | 탈퇴와 권한 이전 | USER-07 | [탈퇴](member/withdrawal.md) · [역할·활동 단계](bunch/roles.md) |

### 콕

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 8.1 | 콕한 장소 목록 | FEED-10 | [장소 콕](place/pins.md) |

### 어드민

| No. | 범위 | 기능 ID | 관련 서버 계약 |
| --- | --- | --- | --- |
| 9.1 | 관리자 로그인 | ADMIN-01 | [관리자 세션](admin/auth.md) |
| 9.2 | 회원·번치 관리 | ADMIN-02 | [회원·번치 관리](admin/suspensions.md) |
| 9.3 | 신고 조회·조치·보존 | ADMIN-03 | [신고 조회](admin/report-query.md) · [신고 처리·이용 제한](admin/report-action.md) · [신고 근거 보존](admin/report-snapshot.md) |
| 9.4 | 스팟 관리 | ADMIN-04 | [스팟](admin/spot.md) |

## 여러 화면이 공유하는 계약

- [금칙어](common/profanity.md)와 [비동기 작업](common/jobs.md)은 여러 도메인이 함께 사용한다. 호출하는 기능은 자신의 입력과 결과만 정하고 공통 규칙을 링크한다.
- 배치·배포·관측은 [환경](../operations/environments.md) · [블루그린 전환](../operations/deployment.md) · [모니터링](../operations/monitoring.md) · [운영 점검과 백업](../infra-handoff.md)에서 확인한다.
- 설계 배경과 대안은 [기술 결정 기록](../adr/)에 남긴다. 이전 데이터 처리 내역은 [이미지 이전 기록](../operations/image-migration.md)을 참고한다.

## 명세 작성과 변경

1. [업데이트 탭](https://docs.google.com/spreadsheets/d/1ScziF7WoYLHRiC_UYJBkKsi0jL6KKQJD2TNDzW1QGfU/edit?gid=9100#gid=9100)의 관련 명세를 따라가서 해당 행의 상세 동작·입출력·예외를 읽는다. 업데이트 ID가 있으면 근거에 함께 적는다.
2. 같은 규칙을 정의한 문서가 있으면 그곳을 고친다. 독립적으로 바뀌는 계약만 분리한다. 파일명은 도메인 아래 영문 소문자와 하이픈으로 짓고 이슈 번호를 넣지 않는다. 도메인마다 README를 만들지 않는다.
3. 시트의 화면 설명을 복제하지 않는다. 서버가 검증하는 조건, 상태 변화와 실패한 뒤의 결과를 작성한다. 필드 목록은 해당 API 계약을 링크한다. 새 요구가 승인된 동작과 충돌하면 근거와 미정 범위를 남기고 확정 전에 구현하지 않는다.
4. 같은 PR에서 관련 테스트·마이그레이션과 이 색인의 경로·번호를 대조한다. 시트만 바뀐 경우에도 서버 영향이 있는지 확인한다. 시트와 저장소의 동기화는 수동이다.

### 새 계약의 최소 예시

~~~md
# 사진 업로드

기획 근거 · 사진함/번들 만들기 3.2.2 · PHOTO-01, PHOTO-02, PHOTO-03
원문 링크 · 확인일 YYYY-MM-DD · 관련 업데이트 또는 승인 근거

## 동작과 권한
누가 어떤 조건에서 요청할 수 있고 무엇이 저장되는가?

## 예외와 재시도
중복, 권한 변경, 처리 중단 시 서버와 클라이언트가 확인할 결과는 무엇인가?

## 검증 기준
정상·실패 사례별 관찰 가능한 결과와 관련 API·테스트 링크
~~~
