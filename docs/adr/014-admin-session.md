# 014 관리자 웹 세션을 앱 인증과 분리한다

accepted · dev 반영 2026-12-02 · 기록 2026-12-30

## 배경

관리자 웹은 브라우저에서 API를 직접 호출한다.
일반 회원의 로그인 상태만으로 신고 조회와 제재 권한을 얻어서는 안 된다.

## 결정

관리자 전용 인증 경계를 두고 12월 14일에 세션 전달 방식을 쿠키로 전환했다.
로그인 응답 본문에는 토큰을 넣지 않는다.
관리 API는 관리자 세션을 검사한다.

## 대안과 변화

앱의 Bearer 토큰을 그대로 사용하거나 웹 코드에서 관리 토큰을 보관하는 방식을 피한다.
쿠키가 자동 전송되므로 브라우저의 요청 출처와 쿠키 속성도 관리해야 한다.

## 결과와 재검토

관리자 웹 도메인이나 프록시 경로를 바꾸면 허용 출처와 로그인·로그아웃 시 쿠키 적용 범위를 함께 확인한다.

## 근거

[#256](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/256) · [#313](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/313) · [#315](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/315)

[admin-auth.md](../specs/admin-auth.md) · [AdminSecurityConfig.kt](../../src/main/kotlin/com/bunch/global/config/AdminSecurityConfig.kt)
