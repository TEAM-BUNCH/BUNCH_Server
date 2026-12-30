# 015 신고 시점의 근거를 원문과 별도로 보존한다

accepted · dev 반영 2026-12-02 · 기록 2026-12-30

## 배경

신고된 댓글이나 번들이 검토 전에 수정·삭제될 수 있다.
현재 원문만 조회하면 신고자가 보던 내용과 관리자가 판단하는 근거가 달라진다.

## 결정

신고를 저장할 때 검토에 필요한 값을 복사한다.
대상 삭제와 신고 기록의 생애주기를 분리한다.
12월 27일에는 숨김 해제와 삭제 시점에 따른 파기 기준을 보완했다.

## 대안과 변화

원문에 대한 참조만 유지하는 방식보다 데이터가 더 남는다.
검토 근거를 남기기 위해 서비스에서 삭제한 원문 전체를 계속 노출할 필요는 없다.

## 결과와 재검토

조회 범위와 파기 책임이 생긴다.
신고 대상을 추가할 때 저장할 최소 필드와 삭제·탈퇴·숨김 상태별 파기 기준을 함께 정한다.
구체 기간은 신고 계약을 따른다.

## 근거

[#258](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/258) · [#261](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/261) · [#346](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/346)

[report-snapshot.md](../specs/report-snapshot.md) · [admin-report-query.md](../specs/admin-report-query.md)
