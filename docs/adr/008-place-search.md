# 008 장소 검색은 클라이언트가 맡고 서버는 선택 결과를 검증한다

accepted · dev 반영 2026-11-13 · 기록 2026-12-30

## 배경

번들과 장소 콕에는 사용자가 선택한 장소 정보가 필요하다.
검색어와 후보 목록은 서버에 저장할 데이터가 아니다.

## 결정

클라이언트가 공급자와 검색 방식을 정한다.
서버는 전달받은 장소의 필드·권한·중복·개수 제한을 검사하고 기존 경로로 저장한다.

## 대안과 변화

검색 프록시와 공급자 전용 자격 증명·캐시를 백엔드에 두지 않는다.
공급자를 바꿔도 저장 계약을 지키면 기존 API를 사용할 수 있다.

## 결과와 재검토

서버의 형식 검증만으로 공급자 데이터의 진위를 보증할 수 없다.
서버 측 장소 식별이나 공급자 간 중복 통합이 필요해지면 책임을 다시 나눈다.

## 근거

[#130](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/130) · [#131](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/131)

[place-search.md](../specs/place-search.md) · [bundle-locations.md](../specs/bundle-locations.md)
