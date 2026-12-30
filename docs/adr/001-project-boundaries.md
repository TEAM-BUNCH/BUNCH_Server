# 001. 단일 Gradle 모듈의 도메인 경계와 계층 구조

accepted · dev 반영 2026-10-17 · 기록 2026-12-30

## 개인 계정과 번치 소속

한 사람이 여러 번치에서 서로 다른 역할을 맡을 수 있다. 한 번치에서 나가도 개인 계정과 다른 번치의 소속은 남는다.
그래서 `member`는 개인 계정과 소셜 식별자를, `bunch`는 번치별 소속과 역할을 관리한다.
`auth`는 로그인과 세션 발급을 맡고 계정 조회·생성은 `member`에 요청한다.

## 한 모듈 안에서의 의존 방향

루트 Gradle 모듈 하나와 기본 패키지 `com.bunch`를 유지한다.
기능별로 패키지를 먼저 나누고 그 안에 필요한 계층만 만든다. 아래 화살표는 코드가 참조하는 방향이다.

```mermaid
flowchart TD
    API["api · 컨트롤러"] --> DTO["api/dto · 요청과 응답"]
    API --> APP["application · 유스케이스와 트랜잭션"]
    INFRA["infra · 스케줄러와 워커"] --> APP
    APP --> DOMAIN["domain · 엔티티와 규칙, Repository"]
    APP --> OTHER["다른 도메인의 서비스 또는 도메인 타입"]
    APP --> GLOBAL["global · 보안, OIDC, Redis 등 공통 기술"]
    INFRA --> GLOBAL
```

컨트롤러가 저장소를 직접 호출하면 같은 작업을 워커에서 실행할 때 권한 검사나 트랜잭션 처리를 빠뜨릴 수 있다.
두 진입점은 `application`에서 같은 작업을 호출한다. `domain`은 `api`·`application`·`infra`에 의존하지 않는다.
다른 기능의 `infra`도 직접 참조하지 않는다.

## 공통 코드가 회원 정책을 알아야 했던 사례

2026-10-17에는 인증과 회원 영속성, 공통 기술 코드를 분리했다.
2026-12-11에는 기존 `controller`·`service`·`dto` 중심 구조를 도메인별 계층으로 통일하고,
중복 처리와 큰 서비스의 책임을 나눴다.

당시 `global`의 JWT 필터가 회원 정지 여부를 확인하려고 `member` 구현을 직접 참조했다.
[역의존을 제거한 변경](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/12a68e20c98941198e762cd65bf62e56ec0c326b)에서
`global`에 [MemberSuspensionCheck](../../src/main/kotlin/com/bunch/global/security/MemberSuspensionCheck.kt)를 두고
`member`의 [MemberSuspensionGuard](../../src/main/kotlin/com/bunch/member/application/MemberSuspensionGuard.kt)가 이를 구현하게 했다.
필터는 실행 중에 회원 상태를 확인하면서도 회원 저장소를 직접 알 필요가 없다.

## 모듈 분리와의 동작 비교

단일 모듈은 한 번에 빌드할 수 있지만 잘못된 패키지 참조도 컴파일될 수 있다.
[구조 테스트](../../src/test/kotlin/com/bunch/global/ArchitectureRuleTest.kt)는 금지된 import와 DTO의 엔티티 노출 등을 검사한다.
모든 순환 의존을 검출하지는 않는다.

Gradle 모듈을 나누면 의존성을 선언하지 않은 모듈의 타입은 컴파일 단계에서 차단할 수 있다.
그만큼 모듈별 빌드 설정과 공개 타입을 따로 관리해야 한다.
패키지 규칙을 지켜도 순환 참조가 반복되거나 특정 기능을 독립 배포해야 할 때 분리를 재검토한다.

## 근거

[#4](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/4) · [#305](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/305) · [#306](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/306)

[초기 구성](https://github.com/TEAM-BUNCH/BUNCH_Server/commit/580cba61d63dbc38e8e9f4f5c6a4256884edd0ac) · [GROUND_RULES.md](../GROUND_RULES.md) · [Gradle 설정](../../settings.gradle.kts) · [인증 서비스](../../src/main/kotlin/com/bunch/auth/application/AuthService.kt)
