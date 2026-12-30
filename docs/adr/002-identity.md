# 002 소셜 계정 식별과 앱 세션을 분리한다

accepted · dev 반영 2026-10-17 · 기록 2026-12-30

## 배경

여러 로그인 제공자가 같은 속성을 제공하지 않는다.
이메일은 제공되지 않거나 바뀔 수 있으며 가입을 끝내지 않은 사용자도 다시 진입할 수 있어야 한다.

## 결정

서버가 제공자의 ID 토큰을 검증하고 제공자와 subject 조합으로 개인 계정을 찾는다.
앱 요청은 서버가 발급한 JWT와 Redis 세션으로 관리하고 가입 단계와 소속은 서버 상태로 조회한다.

## 대안과 변화

이메일을 계정 연결 키로 쓰지 않는다.
제공자 토큰을 앱의 장기 세션으로 계속 쓰면 앱 자체의 재발급과 로그아웃 경계를 분리하기 어렵다.

## 결과와 재검토

로그인 제공자를 추가할 때 검증 규칙과 식별자 충돌을 확인해야 한다.
계정 통합이나 세션 폐기 정책이 바뀌면 기존 기기의 재로그인 경로도 함께 검토한다.

## 근거

[#4](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/4) · [#8](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/8)

[login-onboarding-api.md](../specs/login-onboarding-api.md) · [auth.md](../specs/auth.md)
