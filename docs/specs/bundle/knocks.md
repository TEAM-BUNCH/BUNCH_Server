# 코멘트 미작성자 노크

DRAFT-19 · NOTI-01/02 · IMP-010 · 4.3.15~17 · 5.12.3 27번.
[#367](https://github.com/TEAM-BUNCH/BUNCH_Server/issues/367)과
[1월 2일 이동·발송 결정](https://discord.com/channels/1555888046958973080/1588007430107693177/1588584087935913995)을 따른다.

## 공동 편집 시트

GET과 POST 모두 `/api/v1/bunches/{bunchId}/bundles/{bundleId}/knocks`를 사용한다.
[기능 설정](../../operations/deployment.md#v83-노크)이 OFF면 두 경로 모두 404다.
FE는 출시 전 진입점을 숨긴다. 활성화 후에도 현재 초안의 `permissions.participant=true`인
멤버에게만 코멘트 옆에 노크하기를 표시한다. 참여하지 않은 관리자에게는 권한이 없다.
요청자 자신의 작성 여부는 무관하다. 아래 응답 예시는 공통 응답의 `data`다.

시트를 열 때마다 GET으로 조회한다. 자신을 제외한 현재 미작성 참여자를 코멘트 카드 순으로 받는다.
서버 저장 행이 없거나 내용이 빈 문자열 또는 공백·줄바꿈뿐이면 미작성이다.
작성 후 지운 경우에도 같은 기준을 적용한다.

```json
{"members":[
  {"memberId":12,"nickname":"은우","imageUrl":null,"nextAvailableAt":null},
  {"memberId":15,"nickname":"재현","imageUrl":null,"nextAvailableAt":"2027-01-02T03:00:00Z"}
]}
```

제한 중인 행은 남기고 버튼만 비활성화한다. 전송 가능하면 `nextAvailableAt`은 null이다.
활성 대상이 없으면 전체 버튼도 비활성화한다. 열린 시트의 목록은 실시간으로 교체하지 않는다.

## 전송과 재시도

POST에 UUID 헤더 `Idempotency-Key`를 붙인다. 개별은 ID 하나, 전체는 시트에서 활성인
ID만 명시한다. 서버가 새 참여자를 추가하지 않는다. 빈 배열·중복 ID·본인 포함은 요청 전체 400이다.

```json
{"memberIds":[12,18]}
```

서버는 번치와 번들을 순서대로 잠근 뒤 요청자 권한과 대상별 현재 상태를 확인한다.
같은 초안과 수신자에 대해 마지막 노크 Inbox 생성 시각부터 12시간 미만이면 발신자가 달라도 제한한다.
참여 제외 후 재참여해도 유지하며 정확히 12시간부터 허용한다. 동시 개별·전체 요청도 같은 기준을 쓴다.
대상 중 일부 또는 전부가 자격을 잃어도 200으로 대상별 결과를 반환한다.

```json
{"results":[
  {"memberId":12,"status":"SENT","nextAvailableAt":"2027-01-02T03:00:00Z"},
  {"memberId":18,"status":"ALREADY_COMMENTED","nextAvailableAt":null}
]}
```

| 결과 | 개별 토스트 | nextAvailableAt |
| --- | --- | --- |
| SENT | {닉네임}님을 노크했어요. | 다음 허용 시각 |
| COOLDOWN | {닉네임}님은 이미 노크를 받았어요. | 기존 제한 만료 시각 |
| ALREADY_COMMENTED | {닉네임}님이 이미 코멘트를 남겼어요. | null |
| NOT_PARTICIPANT | {닉네임}님은 참여 멤버가 아니에요. | null |

시트는 유지하고 결과가 온 행은 실패해도 비활성화한다. 전체 요청은 SENT가 한 명이라도 있으면
「모두에게 노크했어요.」, 없으면 「지금 노크할 수 있는 멤버가 없어요.」를 표시한다.
SENT는 Inbox 저장 성공을 뜻하며 기기 수신을 보장하지 않는다.

응답 유실 시 키와 배열을 그대로 재사용한다. 같은 요청은 부분 성공·성공 0건을 포함해
최초 결과와 시각을 그대로 돌려준다. 12시간이 지나도 재발송하지 않는다.
같은 키에 다른 입력은 409 `REQUEST_001`이다. 새 사용자 동작에는 새 UUID를 쓴다.
[알림 저장](../notification/storage.md)과 요청 결과는 함께 커밋하거나 함께 롤백한다.
노크는 번들 revision, 코멘트 version, 24·72시간 자동 독촉 일정 및 취소 상태를 바꾸지 않는다.

## 카드와 푸시에서 열기

`COMMENT_KNOCK`의 target은 `{kind:"DRAFT",bunchId,bundleId}`다.
카드는 목록 항목의 `id`, 푸시는 최상위 `notificationId`를 사용한다. 두 경로 모두
`target.bunchId`와 해당 ID로
`POST /api/v1/bunches/{bunchId}/notifications/{notificationId}/open`을 호출한다.
[open 응답](../notification/api.md)으로 접근 가능 여부를 확인하고, 필요하면 해당 번치로 전환한다.

- 번치 접근 불가 시 이동을 차단한다. 삭제 등으로 `available=false`이면 토스트를 표시한다.
  카드는 목록에 머물고 푸시는 접근 가능한 해당 번치 메인으로 보낸다.
- `publishedDraft`가 있으면 참여 제외 여부와 관계없이 「번들이 업로드됐어요」 모달을 띄우고 확인 후 상세로 이동한다.
- 미발행이면 `GET /api/v1/bunches/{bunchId}/bundles/{bundleId}`로 최신 상태를 확인한다.
  그사이에 발행됐으면 같은 모달을 사용한다. 참여자는 이미 작성했어도 내 코멘트 위치로 이동하고 입력을 자동 활성화하지 않는다.
  참여에서 빠진 번치 멤버는 공동 편집을 보기 전용으로 연다. `permissions.canEdit`을 확인하고 편집과 노크를 막는다.

[1/2 변경분 3.2.6](https://discord.com/channels/1555888046958973080/1588007430107693177/1588585227494625447)에 따라 1·2·3·5·6·27번 모두 비참여 번치 멤버는 스크롤 없이 보기 전용으로 연다.
