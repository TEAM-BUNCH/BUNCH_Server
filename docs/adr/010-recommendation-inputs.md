# 010 추천 조합에서 사진 AI 분석과 이벤트 분기를 제거한다

accepted · dev 반영 2026-11-21 · 기록 2026-12-30

## 배경

11월 19일에 반영한 조합에는 별도 이벤트 번들이 있었다.
11월 21일 반영한 새 조합 명세에서 입력과 분류 기준이 달라졌다.

## 결정

11월 21일 변경을 기준으로 AI 피사체 분석과 별도 이벤트 번들 경로를 제거했다.
새 조합은 설정(`RECO_COMBINATION_ENABLED`)으로 전환하며 기본값은 꺼짐이다.
조합에는 촬영 시각·원본 유형·화질·유사도 등 명세에서 정한 입력을 사용한다.

## 대안과 변화

기존 피사체 분류에 의존하던 조건은 원본 유형과 시간 분포를 이용한 규칙으로 바뀌었다.
이미지 지문과 품질 계산은 계속 필요하다.

## 결과와 재검토

이전 조합과 추천 결과가 달라질 수 있다.
새 입력을 추가할 때는 값이 없는 과거 사진과 구버전 앱, 기존 후보의 재계산 범위를 검토한다.

## 근거

[#176](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/176) · [#201](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/201) · [#202](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/202) · [#203](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/203) · [#230](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/230) · [#231](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/231) · [#235](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/235)

[reco-bundle-combination.md](../specs/reco-bundle-combination.md) · [reco-bundle-traceability.md](../specs/reco-bundle-traceability.md)
