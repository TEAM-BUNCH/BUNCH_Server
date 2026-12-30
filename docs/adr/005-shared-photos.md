# 005. 번치별 사진 중복 판정과 공동 업로더 관리

accepted · dev 반영 2026-10-25 · 기록 2026-12-30

## 사진 한 장과 여러 사람의 업로드 기록

두 멤버가 같은 사진을 올리면 사진함에는 한 장이 보이고 올린 사람은 두 명으로 표시된다.
한 명이 자신의 업로드를 취소해도 다른 사람의 기록은 남아야 한다.
사진함에서 사진이 사라진 뒤에도 발행한 번들은 그 이미지를 계속 보여 줘야 한다.

`Photo`는 번치 사진함의 한 장, `PhotoUploader`는 그 사진을 올린 회원과의 연결, `ImageAsset`은 저장한 이미지 파일을 가리킨다.
발행본은 이미지 자산을 직접 참조하므로 사진함과 독립적으로 보존할 수 있다.

```mermaid
flowchart LR
    A["회원 A의 업로더 기록"] --> P["사진함의 Photo 한 장"]
    B["회원 B의 업로더 기록"] --> P
    P --> I["ImageAsset"]
    PUB["발행 번들의 사진"] --> I
    PUB -.->|사진함에서 삭제하면 연결 해제| P
```

## 같은 원본에서 서로 다른 JPEG가 만들어질 때

처음에는 같은 번치에서 전송 파일의 SHA-256이 같으면 하나로 합쳤다.
같은 원본도 기기마다 축소한 JPEG의 바이트가 달라질 수 있어 2026-11-15부터 선택 입력인 원본 해시를 함께 쓴다.
다른 번치의 사진은 비교하지 않는다.

1. 서버가 전송 파일을 처리할 때는 앱이 보낸 원본 해시로 먼저 후보를 찾는다.
   양쪽 이미지 지문을 비교할 수 있으면 차이가 허용 범위를 넘는 후보를 제외한다.
   한쪽 지문이 없으면 원본 해시 일치를 받아들인다.
2. 원본 해시가 없거나 후보를 채택하지 못하면 전송 파일 해시로 찾는다.
   두 해시 모두 일치하는 사진을 찾지 못하면 새 사진을 만든다.
   지문 차이로 제외한 사진이 이미 차지한 원본 해시는 새 사진에 저장하지 않는다.
3. 같은 사진이 있으면 다른 멤버의 업로더 기록만 추가한다. 본인의 재시도는 기존 사진을 반환한다.
   [직접 업로드](016-direct-photo-upload.md) 사전 검사에서는 전송 파일 해시가 일치하면 파일 전송 전에 이 처리를 끝낼 수 있다.

**동작 비교** — 이미지 지문만으로 합치면 비슷한 연속 사진까지 한 장이 될 수 있다.
현재 지문은 잘못된 원본 해시 일치를 걸러내는 데만 쓴다.
그 대신 원본 해시 없이 다르게 인코딩한 두 파일은 별도 사진으로 남을 수 있다.

## 업로드가 겹쳐도 한 장만 남는 이유

파일 저장 중에는 DB 잠금을 잡지 않는다. 그사이 다른 요청이 같은 사진을 저장할 수 있어
저장 직전에 번치를 다시 잠그고 소속과 중복 여부를 재확인한다. 먼저 저장된 사진이 있으면 그 사진에 합치고
사용하지 않은 파일은 정리한다. 중복 전송이나 파일 저장이 일시적으로 발생할 수 있는 비용을 감수한다.

DB는 번치별로 전송 파일 해시와 값이 있는 원본 해시에 각각 유일성을 적용한다.
`(photo_id, member_id)`도 유일하므로 한 회원의 배지가 두 번 생기지 않는다.

## 삭제 권한과 파일 보존

| 삭제 요청 | 사진함의 결과 |
| --- | --- |
| 공동 업로더가 삭제 | 관리자도 본인이 올렸다면 자기 배지만 빠진다. |
| 마지막 업로더가 삭제 | 사진을 삭제한다. |
| 업로더가 아닌 관리자가 삭제 | 사진과 모든 업로더 기록을 함께 삭제한다. |

사진을 삭제하기 전에 같은 트랜잭션에서 초안의 해당 사진을 빼고, 빈 초안은 삭제한다.
발행본은 `photo_id`만 비우고 이미지 자산과 순서를 유지한다.
번들 정리가 실패하면 업로더 제거와 사진 삭제도 함께 취소한다.

커밋 후 별도 트랜잭션에서 이미지 자산을 삭제해 본다. 다른 참조가 남아 외래 키 제약에 걸리면 파일을 보존한다.
자산 행 삭제까지 커밋한 뒤에만 파일을 지우므로 파일 정리에 실패해도 사진함 삭제는 유지되고 파일이 남을 수 있다.

## 재검토 조건

앱의 축소 방식이나 원본 해시 제공 범위가 바뀌면 여러 기기에서 만든 JPEG로 지문 허용 범위를 다시 검증한다.
원본 해시가 없는 구버전의 재시도와 공동 업로드가 겹치는 경우도 포함한다.

## 근거

[#31](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/31) · [#42](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/42) · [#46](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/46) · [#84](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/84) · [#141](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/141)

[photo-box.md](../specs/photo/upload.md) · [photo-delete.md](../specs/photo/deletion.md) · [photo-foundation.md](../specs/photo/storage.md)

- [중복 판정](../../src/main/kotlin/com/bunch/photo/application/PhotoUploadService.kt) · [업로더 제거](../../src/main/kotlin/com/bunch/photo/application/PhotoService.kt) · [번들 정리](../../src/main/kotlin/com/bunch/bundle/application/BundleService.kt) · [이미지 자산 해제](../../src/main/kotlin/com/bunch/image/application/ImageAssetService.kt)
- [원본 해시 예외](../../src/test/kotlin/com/bunch/photo/PhotoUploadOriginalHashIntegrationTest.kt) · [동시 업로드](../../src/test/kotlin/com/bunch/photo/PhotoUploadConcurrencyTest.kt) · [삭제 권한](../../src/test/kotlin/com/bunch/photo/PhotoDeleteIntegrationTest.kt) · [삭제 실패 시 복구](../../src/test/kotlin/com/bunch/photo/PhotoIntegrationTest.kt)
