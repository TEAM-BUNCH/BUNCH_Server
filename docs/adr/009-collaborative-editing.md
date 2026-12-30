# 009 번들 필드별로 동시 편집 충돌을 처리한다

accepted · dev 반영 2026-11-14 · 기록 2026-12-30

## 배경

여러 사람이 제목을 동시에 입력할 때 마지막 문자열만 저장하면 앞선 입력이 사라진다.
사진 이동과 날짜 변경에는 문자 단위 병합이 필요하지 않다.

## 결정

제목은 Automerge TEXT로 병합하고 날짜는 마지막 저장값, 사진·장소는 항목 ID 기반 변경을 적용한다.
편집 중 표시는 비독점 신호다.
영속 변경과 실시간 전달을 분리한다.

## 대안과 변화

기존 편집 임대 방식으로 화면 전체를 막지 않는다.
자체 CRDT나 별도 동기화 서버 없이 REST와 STOMP를 유지한다.
12월 26일에는 번치 변경·개인 알림에도 커밋 후 전달을 적용했다.

## 결과와 재검토

편집 상태는 단일 서버 메모리에 있어 슬롯 전환 중 이벤트를 재생할 수 없다.
재연결 후 snapshot을 읽는다.
다중 활성 서버나 오프라인 병합이 필요하면 전달과 복구 방식을 함께 재검토한다.

## 근거

[#32](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/32) · [#59](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/59) · [#137](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/137) · [#345](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/345)

[bundle-title-crdt.md](../specs/bundle-title-crdt.md) · [bundle-realtime-107.md](../specs/bundle-realtime-107.md) · [bundle-api.md](../specs/bundle-api.md)
