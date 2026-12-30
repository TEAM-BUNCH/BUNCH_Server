# 010. 사진 내용 분석을 제외한 추천 번들 조합

accepted · dev 반영 2026-11-21 · 기록 2026-12-30

## 추천에 사용할 수 있는 정보

같은 날 여러 모임에서 찍은 사진을 한 묶음으로 제안하면 사용자가 직접 나눠야 한다.
반대로 짧은 시간에 한 사람이 많이 찍은 사진만 대표 카드에 남으면 다른 참여자의 기록을 놓치기 쉽다.
11월 19일자 조합 명세는 이 판단에 쓸 수 있는 데이터의 범위를 바꿨다.
촬영 장소를 식별하거나 사물·장면을 알아내는 과정에서 생기는 개인정보 동의 문제를 피하기 위해
사진 내용 분석과 별도 이벤트 번들 분기를 11월 21일에 제거했다.

## 같은 사진을 다르게 다루는 기준

| 판단 | 이전 규칙 또는 비교 대상 | 변경된 조합 기준 |
| --- | --- | --- |
| 모임 분리 | 별도 이벤트 유형으로 분기 | 일반 번들 한 종류에 촬영 시각과 시간 간격을 적용 |
| 카드 후보 | AI가 판별한 피사체 유형 활용 | 앱의 원본 유형으로 스크린샷과 저장 이미지를 구분 |
| 한 장면 쏠림 | 같은 피사체 유형의 비율 제한 | 짧은 시간대에 찍힌 사진의 비율 제한 |

예를 들어 같은 자리에서 연달아 찍은 사진은 피사체의 이름을 몰라도 시각과 유사도를 비교할 수 있다.
해상도와 선명도 같은 품질 지표, 이미지 지문 계산은 유지한다.
이때 카드에 비슷한 사진이 반복되지 않게 하는 판단과 [사진함에서 업로더를 합치는 판단](005-shared-photos.md)은 다르다.
카드에서 제외해도 사진함의 원본 기록은 남는다.

## 기존 추천과 전환 경계

기본 설정은 `RECO_COMBINATION_ENABLED=false`다. 새 조합을 켜면 목록·상세·번들 생성이 같은 추천 저장소를 읽어야 한다.
화면에 보인 후보와 실제 적용되는 후보가 다르면 사용자가 선택한 사진 묶음을 재현할 수 없다.
코드에 두 경로가 공존하므로 PR 병합만으로 어느 환경에서 새 조합을 사용 중인지 판단하지 않는다.

## 검증과 재검토

촬영 정보가 부족한 과거 사진이나 원본 유형을 보내지 않는 앱에서는 구분 근거가 줄어든다.
입력을 추가할 때는 누락값 처리와 기존 후보의 재계산 범위, 목록에서 선택한 ID로 같은 묶음을 만들 수 있는지 확인한다.
사진의 의미를 추론하는 기능을 다시 제안한다면 먼저 동의 범위와 보관할 데이터를 확정한다.

## 근거

[#176](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/176) · [#201](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/201) · [#202](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/202) · [#203](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/203) · [#230](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/230) · [#231](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/231) · [#235](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/235)

[조합 기준](../specs/recommendation/combination.md) · [원문 대조](../specs/recommendation/traceability.md)

[입력 구성](../../src/main/kotlin/com/bunch/recommendation/application/RecoPhotoInputBuilder.kt) · [조회 통합 테스트](../../src/test/kotlin/com/bunch/recommendation/RecommendedBundleReaderIntegrationTest.kt)
