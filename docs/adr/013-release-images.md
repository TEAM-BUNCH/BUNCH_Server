# 013 검증한 이미지의 커밋 SHA를 배포 대상으로 지정한다

accepted · dev 반영 2026-12-02 · 기록 2026-12-30

## 배경

개발과 운영이 같은 GHCR 저장소의 `latest`를 갱신한다.
한 브랜치의 게시와 배포 사이에 다른 브랜치가 게시하면 실제로 실행되는 코드가 달라질 수 있다.

## 결정

10월 18일에 검증 후 이미지를 게시하는 경로를 도입했다.
12월 2일 변경 이후 CI는 해당 실행의 전체 커밋 SHA 태그를 지정한다.
Gradle 검증과 Docker smoke 경로가 모두 성공해야 게시한다.

## 대안과 변화

수동 실행의 기본 `latest`는 남겨 두되 CI에서 최신 태그를 다시 선택하지 않는다.
조직 이전 뒤에는 게시 경로와 서버의 이미지 참조도 함께 변경했다.

## 결과와 재검토

배포의 출처를 추적할 수 있다.
태그 자체가 불변성을 보장하지는 않는다.
레지스트리 정리 정책을 바꿀 때 이전 SHA를 다시 받을 수 있는지 확인한다.

## 근거

[#7](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/7) · [#271](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/271) · [#310](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/310) · [#314](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/314) · [#323](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/323) · [#351](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/351)

[ci.yml](../../.github/workflows/ci.yml) · [blue-green-deployment.md](../specs/blue-green-deployment.md)
