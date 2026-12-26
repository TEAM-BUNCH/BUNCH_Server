# 어드민 회원·번치 관리 서버·DB 계약

이슈 #282. 원문은 어드민 기능명세 9.2.1~9.2.11(ADMIN-02)이다. 이용 정지 이력이 있는 회원과 번치를 조회한다. 정지 실행은
[신고 처리](admin-report-action.md)가, 해제 API도 같은 문서가 설명한다. 모든 API는 관리자 인증이 필요하다([관리자 인증](admin-auth.md)).

## API

| 메서드·경로 | 용도 | 명세 |
| --- | --- | --- |
| `GET /api/v1/admin/members` | 회원 목록 | 9.2.1~9.2.3 |
| `GET /api/v1/admin/members/{memberId}` | 회원 상세(정지 중·해제됨) | 9.2.4, 9.2.11 |
| `GET /api/v1/admin/members/{memberId}/reports` | 회원 신고 내역 | 9.2.5 |
| `GET /api/v1/admin/bunches` | 번치 목록 | 9.2.7 |
| `GET /api/v1/admin/bunches/{bunchId}` | 번치 상세(정지 중·해제됨) | 9.2.8, 9.2.11 |
| `GET /api/v1/admin/bunches/{bunchId}/reports` | 번치 번들 신고 내역 | 9.2.9 |

정지 이력이 없는 대상의 상세와 회원 신고 내역은 `404`다.

**번치 번들 신고 내역은 정지 이력이 없는 번치도 조회한다**(#296). 번들 신고의 누적 신고에서 이동하기 때문이다(9.3.15).
응답의 `bunch`는 화면 상단의 번치 요약 `{bunchId, name, status, deleted, adminNickname, memberCount}`이고, 회원 신고 내역에서는
`null`이다. `status`는 지금 정지 중이면 `SUSPENDED`, 아니면 `NORMAL`이다. 번치도 신고도 정지 이력도 없는 ID는 `404`다.

## 목록

- 쿼리: `status`(`ALL` 기본, `SUSPENDED`, `RELEASED`), `query`(회원 닉네임 또는 번치 이름, 50자까지), `sort`(`LATEST` 기본,
  `RELEASE_SOON`), `page`(1부터), `size`(기본 20, 최대 100).
- 대상 하나에 한 행이고 **가장 최근 정지**를 기준으로 한다. 기간이 끝났거나 해제된 것은 `RELEASED`다. 따로 도는 작업 없이 시간으로 판단한다.
- `LATEST`는 정지 일시 최신순, `RELEASED`에서는 해제일 최신순이다. `RELEASE_SOON`은 `SUSPENDED`에서만 쓸 수 있고(그 외 `400`) 영구정지가 맨 뒤다.
- `tabCounts`는 선택한 상태 기준의 회원·번치 건수이며 검색어는 반영하지 않는다.
- 회원 `accountStatus`는 `SUSPENDED`, `NORMAL`, `WITHDRAWN`이다. 탈퇴하면 닉네임이 `null`이다. 영구정지 중에 탈퇴한 회원은 `SUSPENDED`
  필터에 남고 가입 상태는 `WITHDRAWN`이다.
- 탈퇴한 회원의 제한은 기록만 읽고 **해제할 수 없다**(서버는 409 `ADMIN_002`). 해제 버튼은 화면이 `WITHDRAWN`을 보고 숨긴다
  (9.2.3, 9.2.4). 해제와 탈퇴가 같은 순간에 오면 해제가 회원 행을 먼저 잠근 쪽을 기다린 뒤 최신 상태로 판단한다(탈퇴가 먼저
  끝나면 409, 해제가 먼저 끝나면 해제된 뒤 탈퇴). 기간제는 원래 종료일에 「해제됨」으로 옮겨 가고, 영구는 기록이 파기될 때까지 「정지 중」에 있다가 목록에서
  빠진다([신고 스냅샷](report-snapshot.md)).
- 회원의 `bunchName`은 가장 먼저 가입한 소속 번치이고 `otherBunchCount`가 나머지 수다(명세에 대표 번치 기준은 없다).
- 삭제된 번치는 목록에 남는다. 이름은 가장 최근 신고에 저장한 값이고, 신고 기록이 파기됐으면 `null`이다.

## 상세

- `lastSuspension`: 최근 정지의 시작·종료·기간·사유와, 끝났으면 `releasedAt`과 `releaseType`(`ADMIN` 관리자 해제, `EXPIRED` 기간 만료).
- 번치의 `cumulativeCount`는 **정지할 때의 번들 누적 횟수**(9.2.8 로직 2, 9.3.14)로 정지할 때 저장한다. `V66` 이전의 정지는 `null`이다.
- `history`: 정지(`SUSPEND`)와 끝난 정지의 해제(`SUSPEND_RELEASE`, 해제 방식 포함)를 최신순으로 준다. 숨김·삭제 조치는 넣지 않는다.
- `reportCounts`: `total`, `actioned`, `dismissed`, `duplicate`(같은 번치가 같은 대상을 다시 신고한 건, 9.3.3 로직 6), `selfDeleted`.
- 번치의 신고는 **번들 신고만** 센다. 번치 자체의 신고를 함께 셀지는 명세에서 정책 확정 전이다(9.2.8 로직 1).

### 자진 삭제 횟수 (9.3.14 로직 6)

- 신고가 접수된 뒤 작성자(번들은 번치)가 스스로 삭제한 콘텐츠 수이며 콘텐츠당 1회다. 탈퇴, 번치 삭제로 함께 사라진 번들, 번들 삭제로 함께
  사라진 댓글은 세지 않는다. 자동 조치를 기록할 때 `moderation_actions.self_deleted`에 구분해 남긴다.
- 범위는 90일 이내이고 마지막으로 끝난 정지 이후다. **지금 정지 중이면 이번 정지가 시작되기 전까지의 범위**를 센다. 정지 중에는 세지 않아
  글자 그대로면 항상 0에 가까워서이며, 기획 확인 전의 해석이다.

## 신고 내역

- 회원은 그 회원이 쓴 댓글·답글의 신고, 번치는 그 번치 번들의 신고이며 신고 한 건이 카드 하나다.
- 쿼리: `status`, `reason`(생략하면 전체), `cursor`, `size`(기본 20, 최대 50). 신고 일시 최신순이다.
- `totalCount`와 `statusCounts`는 필터와 관계없는 전체 기준이다.
- `content`는 신고 접수 때 저장한 댓글 내용 또는 번들 제목이다. `reportNo`로 [신고 상세](admin-report-query.md)를 연다.
- 처리된 신고의 `result`: `HIDDEN`, `DELETED`, `SUSPENDED`(기간 `period` 포함), `SUSPENDED_BULK`, `DISMISSED`, `AUTHOR_DELETED`,
  `AUTHOR_WITHDRAWN`. 그 신고를 처리한 시각에 남긴 처리 기록으로 정한다.

## DB (`V66__suspension_management.sql`)

| 변경 | 용도 |
| --- | --- |
| `bunch_suspensions.counted_bundles` | 정지할 때의 번들 누적 횟수 |
| `moderation_actions.self_deleted` | 자동 조치 중 스스로 삭제한 건. 기존 기록은 원본이 남아 있는 정보로 채운다 |

보존 기간이 지나 파기한 정지 이력은 목록에서도 빠진다(9.3.21, [신고 기록 보존](report-snapshot.md)).
