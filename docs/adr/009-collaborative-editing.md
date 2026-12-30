# 009. 번들 초안의 필드별 동시 편집과 충돌 처리

accepted · dev 반영 2026-11-14 · 기록 2026-12-30

**여러 참여자가 같은 초안을 편집할 수 있도록 독점 편집권을 없앴다.** 제목은 글자 단위로 병합하고 날짜는 서버가 마지막으로 저장한 값을 쓴다. 사진과 장소는 항목 ID로 변경 대상을 지정한다.

## 같은 초안에서도 충돌의 의미가 다르다

한 사람이 제목 앞에 글자를 넣고 다른 사람이 끝을 고치면 두 수정 모두 남길 수 있다. 날짜 두 개를 동시에 선택하면 하나만 남겨야 한다. 사진 한 장을 옮길 때는 다른 사람이 방금 추가한 사진까지 사라져서는 안 된다.

| 변경 대상 | 서버 처리 | 충돌 사례 |
| --- | --- | --- |
| 제목 | 같은 Automerge `TEXT`에서 시작한 두 문서를 병합한다. | 병합 결과가 40자를 넘으면 초안은 그대로 저장하고 길이를 줄일 때까지 발행을 막는다. |
| 날짜 | 서버가 잠금을 얻어 저장한 순서를 따른다. | 이전 버전을 보낸 요청도 유효한 날짜라면 나중에 저장한 값이 남는다. |
| 사진 이동 | 대상과 앞뒤 사진의 번들 행 ID로 최신 목록에서 위치를 찾는다. | 같은 사진의 마지막 새 이동이 이긴다. 예전 요청을 재전송해도 순서를 되돌리거나 삭제된 사진을 되살리지 않는다. |
| 장소 교체 | 행 ID와 순서를 유지하면서 장소를 바꾼다. | 다른 참여자가 그 행을 먼저 지웠다면 중복과 정원을 다시 검사해 새 행으로 끝에 추가한다. |

모든 필드에 마지막 저장값을 적용하면 제목 일부를 잃고, 목록 전체를 교체하면 관련 없는 변경까지 덮어쓸 수 있다. 이는 동작 비교다. 기존 편집권 API와 전용 큐는 11월 14일에 제거했지만 저장 시 참여 권한 검사와 번치 → 번들 순서의 행 잠금은 유지했다.

## 제목을 병합할 때 보존하는 정보

클라이언트는 서버 스냅샷의 Automerge 문서를 복제해 같은 `TEXT`를 편집한다. 새 문서에 똑같은 제목을 써도 원래 문서와 수정 이력을 공유하지 않으므로 서버가 거절한다. 자체 CRDT나 별도 동기화 서버를 두지 않고 기존 REST로 전체 문서를 받는다.

서버는 표시 제목과 문서 바이너리, 제목 버전과 번들 `revision`을 함께 저장한다. 화면에 보이는 글자가 같아도 바이너리가 달라지면 다음 병합에 필요한 이력이 달라져 버전을 올린다. 완전히 같은 상태를 다시 보내면 버전을 올리지 않는다.

## 편집 표시와 저장 결과의 전달

```mermaid
sequenceDiagram
    participant A as 편집자
    participant S as 번들 서버
    participant D as PostgreSQL
    participant B as 다른 참여자
    A->>S: STOMP로 제목 입력 중 신호
    S-->>B: 일시적인 입력 미리보기
    A->>S: REST로 제목 문서 저장 요청
    S->>D: 번치와 번들 잠금 및 최신 상태 조회
    S->>S: 참여 권한과 초안 상태 확인 후 병합
    S->>D: 제목과 문서 및 버전 저장
    D-->>S: 커밋 완료
    S-->>B: STOMP로 제목 변경과 revision 전달
    opt 재연결 또는 revision 누락
        B->>S: REST로 최신 스냅샷 요청
        S-->>B: 저장된 초안과 제목 문서
    end
```

입력 미리보기와 편집 중 표시는 다른 참여자의 저장을 막지 않는다. 내용 변경 이벤트는 커밋 후에만 보낸다.

## 번치 화면과 개인 알림의 갱신

12월 26일부터 번치 변경과 개인 알림도 커밋 후에 전달한다. 저장에 실패한 변경은 화면에 알리지 않는다.
반대로 커밋 뒤 [서버 내 브로커](../../src/main/kotlin/com/bunch/bundle/infra/websocket/BundleSocketConfig.kt)로 전송하다 실패해도 REST 쓰기는 성공으로 남는다.
이때 [화면 갱신 신호](../specs/bundle/api.md#화면별-반영과-복구)는 누락되거나 중복될 수 있다.
앱은 신호 수로 건수를 계산하지 않고 해당 번치의 데이터를 다시 조회한다.
기기별 발송 시도와 재시도가 필요한 푸시는 [별도 아웃박스](007-push-outbox.md)에 남긴다.

## 연결이 끊겼을 때의 한계

편집 중 표시는 서버 한 대의 메모리에만 남는다. 배포 슬롯이 바뀌어 연결이 끊기면 놓친 이벤트를 재생할 수 없다. 앱은 연결이 끊긴 동안 읽기 전용으로 전환하고 재구독 후 최신 스냅샷으로 교체한다. 서버에 도달하지 않은 입력은 이 과정에서 잃을 수 있다.

여러 서버가 동시에 연결을 받게 되면 편집 표시와 변경 이벤트를 서버 간에 전달할 방법이 필요하다. 오프라인 편집까지 허용한다면 미전송 문서 보관과 재접속 시 권한·삭제·발행 상태 확인까지 다시 설계해야 한다.

## 근거

- [초안 수명 주기 #32](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/32) · [기존 실시간 편집 #59](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/59) · [필드별 공동 편집 #137](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/137) · [커밋 후 변경 신호 #345](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/345)
- [제목 병합](../specs/bundle/title.md) · [사진 이동](../specs/bundle/photo-order.md) · [장소 변경](../specs/bundle/locations.md) · [편집 표시](../specs/bundle/presence.md) · [번들 API](../specs/bundle/api.md)
- [문서 병합과 검증](../../src/main/kotlin/com/bunch/bundle/application/TitleCrdtService.kt) · [필드 저장](../../src/main/kotlin/com/bunch/bundle/application/BundleService.kt) · [이벤트 전달](../../src/main/kotlin/com/bunch/bundle/infra/websocket/BundleRealtimeEventListener.kt)
- [동시 입력 테스트](../../src/test/kotlin/com/bunch/bundle/TitleCrdtServiceTest.kt) · [제목 초과와 날짜 저장 테스트](../../src/test/kotlin/com/bunch/bundle/BundleFinalPublishIntegrationTest.kt) · [사진 재이동 테스트](../../src/test/kotlin/com/bunch/bundle/BundlePhotoOrderIntegrationTest.kt) · [장소 교체 테스트](../../src/test/kotlin/com/bunch/bundle/BundleLocationIntentIntegrationTest.kt)
