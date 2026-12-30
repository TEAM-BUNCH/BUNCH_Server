# 011 비공개 R2에 이미지를 두고 읽을 때 권한을 확인한다

accepted · dev 반영 2026-11-25 · 기록 2026-12-30

## 배경

사진은 공동 업로더나 발행 번들이 함께 참조할 수 있다.
저장 비용을 줄이면서 공개 범위와 현재 소속에 따라 조회를 제한해야 한다.

## 결정

Cloudinary에서 비공개 R2로 옮기고 자산에는 객체 키를 보관한다.
목록에는 썸네일, 상세에는 보관본을 제공한다.
권한 확인 뒤 같은 시간대에 재사용 가능한 서명 URL을 만든다.

## 대안과 변화

영구 공개 URL이나 만료되는 주소를 저장하면 권한 변경과 재발급을 처리하기 어렵다.
12월 3일부터 신규 보관본과 썸네일은 WebP로 만들고 기존 JPEG 키도 읽는다.

## 결과와 재검토

이미 발급된 URL과 로컬 캐시는 권한 변경과 동시에 사라지지 않는다.
즉시 회수가 필요하면 서명 유효기간과 캐시 정책을 함께 검토한다.
변환 전 해시와 최종 저장 바이트도 구분해야 한다.

## 근거

[#226](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/226) · [#244](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/244) · [#248](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/248) · [#302](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/302)

[r2-migration.md](../r2-migration.md) · [photo-foundation.md](../specs/photo-foundation.md)
