# 002. 소셜 계정 식별과 로그인별 세션 관리

accepted · dev 반영 2026-10-17 · 기록 2026-12-30

## 같은 계정으로 여러 기기에서 로그인할 때

이메일은 제공자가 전달하지 않거나 사용자가 바꿀 수 있다. 서버는 검증한 제공자와 `subject`의 조합으로만
계정을 찾는다. 이메일이 같아도 계정을 합치지 않고, 제공자가 다르면 같은 `subject`도 다른 식별자로 취급한다.

2026-10-17 [초기 구현](https://github.com/TEAM-BUNCH/BUNCH_Server/blob/08d36e6/src/main/kotlin/com/bunch/global/redis/RefreshTokenRedisRepository.kt)은
회원당 재발급 토큰 하나를 저장했다. 다른 기기에서 로그인하면 이전 기기는 더 이상 재발급을 받을 수 없었다.
2026-10-18 [#8](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/8)에서 로그인마다 세션 ID(`sid`)를 발급하도록 바꿨다.
전환 시 `sid`가 없는 기존 토큰을 쓰던 기기는 다시 로그인해야 했다.

## 로그인과 재발급

```mermaid
sequenceDiagram
    participant C as 앱
    participant A as 인증 서비스
    participant R as Redis
    participant M as 회원 저장소
    C->>A: 소셜 로그인
    A->>A: 제공자별 ID 토큰 검증
    A->>R: 검증한 ID 토큰의 최초 사용 기록
    alt 이미 사용한 ID 토큰
        A-->>C: 로그인 거절
    else 최초 사용
        A->>M: 제공자와 subject로 계정 조회 또는 생성
        A->>R: 새 sid에 회원 ID와 재발급 토큰 해시 저장
        A-->>C: 같은 sid의 access와 refresh 발급
    end
    C->>A: 재발급 요청
    A->>A: refresh 서명과 만료, 토큰 종류 확인
    A->>R: 세션과 회원 일치 확인
    A->>M: 회원 상태 확인
    A->>R: 기존 값이 일치할 때만 해시와 만료 시간 교체
    alt 교체 성공
        A-->>C: 기존 sid로 새 토큰 쌍 발급
    else 이미 교체되거나 삭제된 세션
        A-->>C: 재발급 거절
    end
```

서버는 서명·발급자·대상·유효 시간과 제공자별 nonce 규칙을 확인한다.
Redis에 ID 토큰의 해시를 검증 허용 기한까지 한 번만 등록해 같은 토큰의 재사용을 막는다.
서로 다른 유효한 토큰으로 첫 로그인이 겹치면 PostgreSQL에서 같은 식별자의 조회·생성을 잠금으로 직렬화한다.
계정은 하나만 만들고 각 로그인에는 독립된 세션을 준다.

## 재발급과 로그아웃이 겹칠 때

Redis는 회원 ID와 기존 refresh 해시를 비교하고 새 값으로 교체하는 작업을 한 번에 처리한다.
같은 refresh로 동시에 요청하면 하나만 성공한다. **기존 access는 세션이 살아 있는 동안 자체 만료 시각까지 유효하다.**

로그아웃은 현재 `sid`만 삭제한다. 삭제가 먼저 끝나면 뒤늦은 재발급은 비교에 실패하고,
교체가 먼저 끝나도 로그아웃이 같은 `sid`를 지운다. 다른 기기의 세션은 유지된다.

## 세션 확인 비용과 재검토 조건

**동작 비교** — 제공자 토큰을 앱 세션으로 계속 쓰면 제공자의 만료 정책과 앱의 재발급 주기를 분리하기 어렵다.
앱 JWT의 서명과 만료만 확인하면 Redis 조회는 줄지만 로그아웃한 기기의 access가 만료 전까지 통과할 수 있다.

현재 보호된 요청은 JWT와 Redis 세션을 함께 확인한다. 세션이 없으면 401, 인증 필터가 Redis를 조회할 수 없으면 503이다.
로그인에 성공해도 가입 단계와 번치별 권한은 서버가 별도로 판단한다.
계정 통합이나 전체 기기 로그아웃 정책이 생기면 기존 세션의 귀속과 재로그인 범위를 다시 정한다.

## 근거

[#4](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/4) · [#8](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/8)

[login-onboarding-api.md](../specs/auth/api.md) · [auth.md](../specs/auth/login.md)

- [인증 서비스](../../src/main/kotlin/com/bunch/auth/application/AuthService.kt) · [회원 등록](../../src/main/kotlin/com/bunch/member/application/SocialMemberRegistry.kt) · [세션 교체](../../src/main/kotlin/com/bunch/global/redis/RefreshTokenRedisRepository.kt)
- [소셜 로그인 흐름](../../src/test/kotlin/com/bunch/global/flow/SocialLoginFlowIntegrationTest.kt) · [동시 재발급과 로그아웃](../../src/test/kotlin/com/bunch/global/redis/RealRedisIntegrationTest.kt) · [인증 필터 장애 처리](../../src/test/kotlin/com/bunch/global/security/JwtAuthenticationFilterTest.kt)
