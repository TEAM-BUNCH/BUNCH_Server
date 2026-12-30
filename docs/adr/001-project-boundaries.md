# 001 단일 Gradle 모듈 안에서 도메인 경계를 나눈다

accepted · dev 반영 2026-10-17 · 기록 2026-12-30

## 배경

개인 계정과 그룹 소속은 모두 회원으로 불리지만 변경되는 규칙이 다르다.
한 패키지에서 영속 모델과 API를 공유하면 변경 범위를 파악하기 어렵다.

## 결정

루트 모듈과 `com.bunch`를 유지한다.
개인 계정은 `member`, 번치 소속은 `bunch`가 담당한다.
공통 기술 처리는 `global`에 두고 기능 도메인에 역으로 의존하지 않는다.

## 대안과 변화

12월 11일에 기존 `controller·service·dto` 중심 구성을 도메인별 `api·application·domain·infra`로 정리했다.
도메인마다 네 폴더를 미리 만들지는 않는다.

## 결과와 재검토

한 번에 빌드할 수 있지만 패키지 경계는 빌드만으로 강제되지 않는다.
순환 참조가 반복되거나 독립 배포가 필요할 때 모듈 분리를 검토한다.

## 근거

[#4](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/4) · [#305](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/305) · [#306](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/306)

[초기 구성](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/580cba61d63dbc38e8e9f4f5c6a4256884edd0ac) · [GROUND_RULES.md](../GROUND_RULES.md)
