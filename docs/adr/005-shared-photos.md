# 005 사진 한 장에 업로더 여러 명을 연결한다

accepted · dev 반영 2026-10-25 · 기록 2026-12-30

## 배경

같은 번치의 멤버들이 동일한 파일을 올려도 사진함에는 한 장만 보여야 한다.
한 명이 삭제해도 다른 업로더의 기록이나 발행 번들에서 쓰는 이미지는 보존해야 한다.

## 결정

`Photo`와 업로더 기록을 분리하고 번치 안에서 중복을 합친다.
마지막 업로더가 빠질 때 사진을 지우며, 이미지 파일 정리는 다른 참조가 남았는지 별도로 확인한다.

## 대안과 변화

축소한 JPEG는 기기에 따라 바이트가 달라진다.
11월 15일부터 선택 입력인 원본 해시로 후보를 찾고 지문을 비교할 수 있으면 잘못된 일치를 걸러낸다.
후보가 없으면 전송 파일 해시를 사용한다.

## 결과와 재검토

시각적 유사성만으로 다른 사진을 합치지 않는다.
앱의 변환 방식이 바뀔 때는 원본 해시가 없는 구버전과 동시 요청의 중복 판정을 다시 검증한다.

## 근거

[#31](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/31) · [#42](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/42) · [#46](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/46) · [#84](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/84) · [#141](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/141)

[photo-box.md](../specs/photo-box.md) · [photo-delete.md](../specs/photo-delete.md) · [photo-foundation.md](../specs/photo-foundation.md)
