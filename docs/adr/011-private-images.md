# 011. 비공개 R2 이미지 저장과 조회 권한 검증

accepted · dev 반영 2026-11-25 · 기록 2026-12-30

사진 한 장을 여러 업로더와 발행 번들이 함께 참조한다. 사진함에서 지운 사진도 발행 번들에는 남을 수 있다.
**파일은 비공개 R2에 보관하고, 조회 API가 요청자의 현재 권한을 확인한 뒤에만 읽기용 URL을 발급한다.**

## 저장소와 조회 권한을 분리한 이유

저장 비용을 줄이기 위해 Cloudinary에서 R2로 옮겼다. 당시 Cloudflare Images와 Worker를 추가하는 방안은
[변환 비용과 별도 운영 부담](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/b44c142) 때문에 제외했다.
대신 서버가 보관본과 썸네일을 직접 만들고 두 객체의 저장과 정리를 책임진다.

DB의 `image_assets.object_key`에는 보관본 경로만 남긴다. 같은 디렉터리에서 같은 확장자의 썸네일 경로를 구한다.
이렇게 하면 서명이 만료돼도 자산 ID와 [공동 사진의 참조 관계](005-shared-photos.md)를 바꿀 필요가 없다.

## 같은 사진을 다시 열 때

```mermaid
sequenceDiagram
    participant C as 앱
    participant A as 조회 API
    participant S as 서버 내부 서명 모듈
    participant R as 비공개 R2
    C->>A: 사진함 또는 번들 조회
    A->>A: 인증과 해당 화면의 소속·공개 범위 검사
    alt 조회 불가
        A-->>C: 이미지 URL 없이 요청 거절
    else 조회 허용
        A->>S: 목록은 썸네일 키, 상세는 보관본 키
        S-->>A: 현재 시간대의 서명 GET URL
        A-->>C: 조회 결과와 URL
        opt 기기에 쓸 수 있는 캐시가 없을 때
            C->>R: 서명 URL로 이미지 요청
            R-->>C: 이미지 반환
        end
    end
```

서버는 서명할 때 R2에 객체가 있는지 조회하지 않는다. 목록의 사진 수만큼 원격 요청을 보내지 않아도 되지만,
서명에 성공해도 객체가 누락됐다면 앱의 다운로드는 실패한다. URL이 만료되면 같은 조회 API를 다시 호출한다.
멱등 요청의 성공 결과를 다시 줄 때도 권한을 확인하고 URL을 새로 계산한다.

## 캐시와 화질을 조정한 과정

- **11월 25일** 최초 서명의 유효 시간은 30분이었다. **11월 26일** 피드를 다시 열 때 캐시를 재사용하도록
  서명 기준을 UTC 정시로 맞췄다. 같은 버킷·키·서명 자격으로 10시 05분과 10시 55분에 만든 URL은 같고
  모두 12시에 만료된다. 11시부터 새 URL을 발급해도 앞서 발급한 URL은 12시까지 유효하다.
- **11월 26일** 정사각형으로 자른 썸네일과 상세 사진의 구도가 달라 전체 비율을 유지하는 축소 방식으로 바꿨다.
  기존 JPEG 썸네일만 서명 쿼리를 달리해 기기가 이전 정사각형 캐시와 구분하도록 했다.
- **12월 3일** 신규 보관본과 썸네일을 WebP로 전환했다. 기존 JPEG 키도 계속 읽고 삭제한다.
  보관본은 입력 해상도를 유지하지만 JPEG 바이트는 달라진다. 중복 판정용 파일 해시는 변환 전 입력에서 구한다.

## 실패 비용과 재검토 조건

**동작 비교**로 보면 영구 공개 URL은 탈퇴 후에도 같은 주소로 접근할 수 있고, 매번 다른 URL을 발급하면
기기가 같은 사진을 캐시에서 찾기 어렵다. 현재 방식은 권한을 잃은 사람에게 새 URL 발급을 거절해도
이미 발급한 URL과 기기에 저장한 바이트는 남는다. 즉시 회수가 필요해지면 서명 수명과 기기 캐시 정책을 함께 재검토한다.

보관본 저장 후 썸네일 저장이 실패하거나 저장 응답이 유실되면 두 객체 모두 삭제를 시도한다.
한쪽 삭제가 실패해도 다른 쪽은 시도하지만 잔여 객체가 생길 수 있다. 임시 파일 전송과 완료 판정은
[ADR 016](016-direct-photo-upload.md)에서 다룬다.

## 근거

- [R2 전환 #226](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/226) · [피드 캐시 #244](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/244) · [구도 보존 #248](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/248) · [WebP 전환 #302](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/302)
- [이전 이력](../operations/image-migration.md) · [저장과 표시 URL 계약](../specs/photo/storage.md) · [사진 조회](../../src/main/kotlin/com/bunch/photo/application/PhotoQueryService.kt) · [R2 서명과 삭제](../../src/main/kotlin/com/bunch/global/image/R2ObjectStorage.kt)
- [소속·사진 상태별 조회 테스트](../../src/test/kotlin/com/bunch/photo/PhotoDetailIntegrationTest.kt) · [서명 경계와 저장 실패 테스트](../../src/test/kotlin/com/bunch/global/image/R2ObjectStorageTest.kt)
