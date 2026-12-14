# BUNCH Server

> **가까운 사람들이 찍은 사진을 공동 사진함에 모으고, 경험 단위의 번들(Bundle)을 함께 완성해 그룹의 기록과 캐릭터(뭉치)를 쌓아가는 그룹 아카이빙 서비스**

![Kotlin](https://img.shields.io/badge/Kotlin-1.9.25-7F52FF?logo=kotlin&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.4-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white)
![WebSocket STOMP](https://img.shields.io/badge/WebSocket-STOMP-010101)

![BUNCH Service Cover](docs/images/bunch-cover.jpg)

## 프로젝트 소개

**BUNCH**는 가까운 친구·크루·모임 단위의 **번치(Bunch)**를 만들어 각자 찍은 사진을 하나의 공동 사진함에 모으고, 실시간 공동 편집을 거쳐 경험 단위의 게시물인 **번들(Bundle)**을 함께 발행하는 그룹 아카이빙 플랫폼입니다.

- **대상 클라이언트**: WebView로 감싼 iOS 앱(`Expo / WKWebView`), Next.js Web BFF(`/api/*`), Vite 기반 Admin 웹 및 공개 웹 초대장
- **핵심 사용자 흐름**:
  ```text
  사진 업로드 (공동 사진함)
    → 직접 선택 또는 추천 번들(Bundle Candidate) 적용
    → 실시간 공동 편집 (Bundle Draft · Automerge CRDT & WebSocket/STOMP)
    → 참여 멤버별 코멘트 작성 후 발행
    → 번치 뭉치(Stage) 성장 & 공개 피드 연결
  ```
- **저장소**: [Kusitms-34th-Bunch/BUNCH_Server](https://github.com/Kusitms-34th-Bunch/BUNCH_Server)

---

## 주요 기능

| 영역 | 패키지 | 핵심 기능 |
| --- | --- | --- |
| **인증 · 온보딩** | `auth`, `member` | Kakao · Google · Apple 네이티브 SDK ID Token OIDC(JWKS) 검증, Redis 세션·JWT 관리(WS 단기 토큰 포함), 약관 동의·프로필 설정·탈퇴 |
| **번치 · 멤버십** | `bunch` | 번치 생성·초대 링크/코드 발급·참여, 역할(`OWNER` / `CO_OWNER` / `MEMBER`) 관리, 발행 번들 수 기반 뭉치 Stage 계산, 이용 제한 |
| **공동 사진함 · 추천** | `photo`, `recommendation`, `image` | 파일 해시/이미지 지문 기반 중복 사진 병합(공동 업로더 목록), 날짜/위치 기반 번들 후보·조합 추천, WebP 변환 및 R2 공용 `image_assets` 참조 보호 |
| **실시간 공동 편집** | `bundle` | REST + WebSocket/STOMP(`/ws`) 기반 공동 Draft 편집, Automerge 제목 CRDT, 비독점 presence(`BEGIN`/`END`/`TYPE`), 사진 픽, `Idempotency-Key` 멱등성 |
| **피드 · 소셜 · 장소 · 콕** | `feed`, `social`, `place`, `kok` | Keyset 커서 기반 공개 피드, 번치 단위 팔로우·좋아요·신고·차단, 개인+번치 배지 댓글/답글, 번들 위치·장소 콕(`pinned_places`), 광고 노출 |
| **알림 · 푸시 · 비동기** | `notification`, `push`, `global/job` | 앱 내 알림 및 APNs HTTP/2 푸시(딥링크 포함), 외부 큐 없이 DB 기반 `async_jobs` 점유·재시도 워커로 후처리 및 푸시 복구 |
| **운영 관리 · 안전** | `admin`, `report`, `global` | 관리자 인증·신고 접수/조치·번치/회원 이용 정지 및 푸시 알림, 불변 금칙어 사전 검사(`profanity`) |

---

## 시스템 아키텍처

![BUNCH System Architecture](docs/images/system-architecture.png)

- **CI/CD & 무중단 롤아웃**
  - GitHub `dev` / `main` 푸시 및 PR 시 GitHub Actions에서 PostgreSQL 16 · Redis 7 서비스 컨테이너 기반 빌드·통합 테스트 및 Compose 검증(`deploy/validate_compose.sh`) 수행
  - 앱 빌드 입력 변경 시 GHCR에 `latest` 및 전체 커밋 SHA 태그를 게시하고, `deploy` 잡이 GitHub Environments(`dev` / `prod`) · Tailscale SSH 키 인증을 통해 `dev`(홈서버 `~/dev`)와 `main`(운영 앱 서버 `~/prod`)에 자동 배포(Nginx Blue/Green 전환)
- **인프라 & 트래픽 경로**
  - Monorepo 클라이언트(iOS App · Next.js Web BFF · Vite Admin) → Cloudflare HTTPS/WSS → `cloudflared` Tunnel → Nginx → Spring Boot API(`8080`)
  - 운영 앱 서버는 VPC 사설망으로 분리된 DB 서버(PostgreSQL 16 TLS + Redis 7 인증)에 연결하고, 홈서버 개발 환경은 로컬 DB·Redis로 독립 운영하며, Cloudflare R2 Private Bucket 및 APNs HTTP/2 푸시와 연동
- **인증 흐름 (Native SDK + OIDC)**
  - iOS 네이티브 SDK(Kakao / Google / Apple)에서 발급받은 ID Token을 `POST /api/v1/auth/{provider}/login`으로 전달 → 서버가 제공자 JWKS로 서명·클레임 검증 → Redis 세션 생성 및 Access/Refresh JWT 발급
- **관측성 & 알림**
  - API 포트(`8080`)와 내부 관리 포트(`8081`, `/actuator/health`·`/actuator/prometheus`) 분리
  - Alloy → Loki(요청 로그), Prometheus(메트릭), Grafana 대시보드 통합 조회 및 5xx·수집 중단 감지 시 Discord Webhook 알림 전송

---

## 데이터베이스 설계 (ERD)

![BUNCH Database ERD](docs/images/erd.jpg)

PostgreSQL 16 + Flyway 마이그레이션(`V1`~`V70`)과 JPA `validate` 전략으로 스키마 정합성을 관리합니다.

- **계정 · 인증**: `members`, `external_identity`, `member_consents`
- **번치 · 멤버십 · 관계**: `bunches`, `bunch_memberships`, `bunch_invitations`, `bunch_follows`, `bunch_blocks`, `bunch_action_requests`, `bunch_access_notices`, `bunch_report_windows`, `bunch_profile_reports`
- **사진 · 이미지 자산 · 추천**: `image_assets`, `photos`, `photo_uploaders`, `photo_image_fingerprints`, `photo_reco_features`, `bundle_candidates`, `candidate_photos`, `recommended_bundles`, `recommended_bundle_photos`, `recommended_used_photos`, `recommended_bundle_recalc_queue`, `recommendation_dirty_dates`
- **번들 · 실시간 편집 · 장소**: `bundles`, `bundle_photos`, `bundle_participants`, `bundle_comments`, `bundle_photo_picks`, `bundle_photo_order_marks`, `bundle_locations`, `pinned_places`, `bundle_requests`
- **피드 · 소셜 · 운영**: `social_bundle_likes`, `social_comments`, `social_content_reports`, `feed_content_hides`, `feed_advertisements`, `feed_advertisement_hides`, `admin_accounts`
- **알림 · 푸시 · 비동기 작업**: `notifications`, `push_devices`, `push_preferences`, `push_jobs`, `async_jobs`

---

## 기술 스택

| 구분 | 기술 |
| --- | --- |
| **언어 · 프레임워크** | Kotlin 1.9.25 · Spring Boot 3.5.4 |
| **JVM · 빌드** | JDK 21 · Gradle 8.14.3 (Kotlin DSL) |
| **API · 실시간** | Spring MVC REST · Spring WebSocket / STOMP · Automerge CRDT (`0.0.9`) · springdoc OpenAPI |
| **인증 · 보안** | Spring Security · OAuth2 JOSE (OIDC/JWKS) · JJWT |
| **데이터 · 저장소** | PostgreSQL 16 · Redis 7 · Flyway · Spring Data JPA (`validate`) · AWS SDK S3 (Cloudflare R2) · WebP (`webp-imageio`) |
| **푸시 · 비동기** | APNs (HTTP/2) · DB 기반 `async_jobs` 워커 |
| **인프라 · 관측** | Docker Compose · Nginx (Blue/Green) · Cloudflare Tunnel · GitHub Actions · GHCR · Actuator · Alloy · Loki · Prometheus · Grafana · Discord |

---

## 프로젝트 구조

루트 단일 Gradle 모듈(`com.bunch`) 구조로, 기능 도메인은 `api / api.dto / application / domain / infra` 계층을 따르고 공통 기술 처리는 `global`에 둡니다.

```text
BUNCH_Server/
├── README.md / AGENTS.md / CLAUDE.md / CONTRIBUTING.md
├── compose.yml                     # 로컬 PostgreSQL 16 · Redis 7
├── deploy/                         # 운영 Compose · 모니터링 프로비저닝
├── loadtest/                       # k6 로컬 조회 API 부하 테스트
├── docs/
│   ├── PRD.md                      # 제품 요구사항 및 우선순위
│   ├── GROUND_RULES.md             # 개발 순서 · 구현 · 검증 규칙
│   ├── images/                     # README 프로젝트 이미지 자산
│   └── specs/                      # 도메인별 확정 Spec 및 API 계약
├── .github/workflows/              # CI · 자동 롤아웃 · Discord 알림 워크플로우
├── build.gradle.kts / Dockerfile
└── src/
    ├── main/kotlin/com/bunch/
    │   ├── BunchApplication.kt
    │   ├── auth/                   # 소셜 OIDC 로그인 · JWT 재발급 · WS 토큰
    │   ├── member/                 # 약관 · 프로필 · 개인 계정 · 온보딩 · 탈퇴
    │   ├── bunch/                  # 번치 생성 · 멤버십 · 초대 · 홈/프로필 · 정지 제한
    │   ├── photo/                  # 공동 사진함 · 중복 병합 · 날짜/삭제/상세
    │   ├── recommendation/         # 번들 후보 · 추천 번들 조합 계산
    │   ├── bundle/                 # 번들 생성 · STOMP/CRDT 공동 편집 · 픽 · 발행
    │   ├── place/                  # 번들 장소 · 장소 검색
    │   ├── kok/                    # 장소 콕 · 스팟 조회 및 지표
    │   ├── feed/                   # 공개 피드 · 광고 · 스팟 지표
    │   ├── social/                 # 팔로우 · 좋아요 · 댓글 · 신고 · 차단 · 피드 접근/숨김
    │   ├── report/                 # 신고 스냅샷 및 처리 내역
    │   ├── admin/                  # 관리자 인증 · 신고 조치 · 이용 정지 관리
    │   ├── notification/           # 앱 내 알림 · 리마인드·보존 정책
    │   ├── push/                   # APNs 푸시 기기·설정·전송 워커
    │   ├── image/                  # 공용 이미지 자산 · 커밋 후 정리
    │   └── global/                 # config / security / oidc / redis / image / job / profanity 등
    ├── main/resources/
    │   ├── db/migration/           # Flyway SQL (V1 ~ V70)
    │   └── profanity/              # 번들 기본 금칙어 사전 및 SOURCES.md
    └── test/kotlin/com/bunch/      # 도메인별 통합 · 회귀 테스트
```

---

## 로컬 실행 및 검증

JDK 21과 Docker Compose가 필요합니다. 저장소 루트에서 실행합니다.

### 1. 로컬 서버 기동

```bash
cp .env.example .env
# .env의 JWT_SECRET에 `openssl rand -base64 64`로 생성한 Base64 키를 입력합니다.
docker compose up -d --wait
set -a
. ./.env
set +a
./gradlew bootRun --args='--spring.profiles.active=local'
```

- **Swagger UI**: <http://localhost:8080/swagger-ui/index.html> (운영 프로필에서는 기본 비활성화)
- **OpenAPI JSON**: <http://localhost:8080/v3/api-docs>
- **중지**: `docker compose down` (볼륨 삭제 옵션 사용 시 로컬 DB 데이터가 삭제되므로 주의)

### 2. 전체 빌드 및 통합 테스트 검증

실제 PostgreSQL · Redis를 기동한 뒤 최초 한 번 테스트 DB(`bunch_test`)를 생성합니다.

```bash
docker compose exec -T postgres createdb -U bunch bunch_test
DB_URL=jdbc:postgresql://localhost:5432/bunch_test ./gradlew clean build
```

- 통합 테스트는 `test` 프로필과 로컬 JWKS / HTTP stub을 사용하므로 실제 소셜 제공자·운영 자격 증명이 필요하지 않습니다.
- 실제 iOS SDK · WebView · Universal Link 연동은 앱과 제공자 설정 준비 후 별도로 수동 검증합니다.

<details>
<summary><strong>환경 변수 상세 안내 (공통 · 인증 · 가입/스토리지 · Admin · 비동기 작업)</strong></summary>

#### 공통 환경 변수
| 변수 | 용도 / 로컬 기본값 |
| --- | --- |
| `SERVER_PORT` | 앱 포트 / `8080` |
| `DB_URL` | `jdbc:postgresql://localhost:5432/bunch` |
| `DB_USERNAME` / `DB_PASSWORD` | 로컬 전용 `bunch` / `bunch_local` |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` |
| `REDIS_PASSWORD` / `REDIS_SSL_ENABLED` | Redis 비밀번호 / TLS 사용 여부 (`빈 값` / `false`) |
| `POSTGRES_DB` | Compose 최초 DB / `bunch` |
| `BUNCH_WS_ALLOWED_ORIGINS` | STOMP WebSocket을 허용할 브라우저 Origin 목록(쉼표 구분) / `http://localhost:3000` |
| `PROFANITY_DICTIONARY_PATH` | 외부 금칙어 JSON 경로. 비우면 번들 사전 사용 / 빈 값 |

- 프로필은 `local / test / dev / prod`이며, 실제 운영 자격 증명은 커밋하지 않습니다.

#### 인증 환경 변수
| 변수 | 현재 구현 용도 |
| --- | --- |
| `JWT_SECRET` | 디코딩 후 64바이트 이상인 Base64 키 (`openssl rand -base64 64`) |
| `APPLE_CLIENT_ID` / `APPLE_TEAM_ID` / `APPLE_KEY_ID` / `APPLE_PRIVATE_KEY` | Apple OIDC audience 및 탈퇴 연동(토큰 취소) 설정 |
| `GOOGLE_CLIENT_ID` | Google 서버용 Client ID |
| `KAKAO_NATIVE_APP_KEY` | Kakao Native App Key / 허용 audience |

#### 가입 · 온보딩 · 스토리지 · Admin 설정
| 변수 | 용도 |
| --- | --- |
| `TERMS_SERVICE_VERSION` / `TERMS_PRIVACY_VERSION` / `TERMS_AGE_VERSION` | 앱 승인 원문과 일치하는 필수 약관 버전 (미설정 시 503) |
| `TERMS_DEMOGRAPHICS_VERSION` | 분석 목적 선택 개인정보 동의 버전 |
| `R2_ENDPOINT` / `R2_BUCKET` / `R2_ACCESS_KEY_ID` / `R2_SECRET_ACCESS_KEY` | Cloudflare R2 이미지 업로드 · Signed GET · 삭제 ([R2 전환 문서](docs/r2-migration.md)) |
| `BUNCH_INVITATION_BASE_URL` | 공개 웹 · 앱에 연결할 초대 URL 접두사 (로컬 기본 `http://localhost:3000/invite`) |
| `ADMIN_USERNAME` / `ADMIN_PASSWORD_HASH` | 초기 BUNCH Admin 계정 생성용 (둘 다 설정 시 기동 시 생성, [Admin 인증 Spec](docs/specs/admin-auth.md)) |
| `ADMIN_CORS_ALLOWED_ORIGINS` | Admin CORS 허용 Origin (쉼표 구분, 기본 `http://localhost:5173`) |
| `ADMIN_COOKIE_SECURE` | Admin 세션 쿠키의 `Secure` 여부(기본 `true`, 로컬 HTTP만 `false`). `SameSite`는 `Strict`로 고정 |

#### 비동기 작업 워커 설정 (`async_jobs`)
| 설정 | 기본값 | 용도 |
| --- | --- | --- |
| `async-job.worker.enabled` | `true` | 주기 실행 (테스트 프로필은 `false`, `AsyncJobWorker.runOnce` 직접 호출) |
| `async-job.worker.poll-interval-ms` / `batch-size` | `2000` / `10` | 확인 주기와 한 번에 가져올 작업 수 |
| `async-job.worker.lease-seconds` | `300` | 실행 중 점유 유지 시간 (만료 시 다른 실행기가 재인수) |
| `async-job.retry.max-attempts` / `base-seconds` | `5` / `10` | 최대 시도 횟수와 지수 백오프 기본 간격 (최대 1시간) |

</details>

<details>
<summary><strong>실시간 번들 프로토콜 · 금칙어 · 부하 테스트 · 운영 모니터링 및 CI/배포</strong></summary>

#### 실시간 번들 프로토콜
- REST 기본 경로는 `/api/v1/bunches/{bunchId}/bundles`, STOMP endpoint는 `/ws`입니다.
- REST는 access JWT를 사용하며 STOMP CONNECT는 `POST /api/v1/auth/ws-token`으로 발급한 60초 WS JWT를 사용합니다(WebSocket URL에 토큰 미포함).
- 제목은 [제목 CRDT](docs/specs/bundle-title-crdt.md)(Automerge)로 글자 단위 병합하고, 날짜는 마지막 저장값, 사진·장소는 ID 기반 의도를 서버에서 재적용합니다.
- [편집 상태](docs/specs/bundle-realtime-107.md)는 `BEGIN`/`END`/`TYPE` 기반 비독점 presence 신호이며 `/user/queue/bundle-activity`에서 활동 응답을 수신합니다.
- 상세 계약은 [번들 API 계약](docs/specs/bundle-api.md) 및 [장소 계약](docs/specs/bundle-locations.md)을 따릅니다.

#### 공통 금칙어 사전 & 로컬 부하 테스트
- 금칙어 검사는 [공통 금칙어 검사 계약](docs/specs/profanity.md)을 따르며 기본 사전은 [`src/main/resources/profanity/`](src/main/resources/profanity/)([`SOURCES.md`](src/main/resources/profanity/SOURCES.md))에 번들됩니다.
- k6 기반 조회 API 로컬 부하 테스트 준비·기준은 [로컬 부하 테스트 안내](loadtest/README.md)를 따릅니다.

#### 운영 모니터링 및 Compose 검증
운영 앱 Compose(`deploy/compose.yaml`)는 관리 포트(`8081`)를 외부에 공개하지 않으며, 최근 1분 5xx 로그 1건 이상 및 메트릭 수집 중단(1분 유지) 시 Discord로 알립니다. 설정 변경 시 Docker 환경에서 아래 스크립트로 검증합니다.

```bash
test -f deploy/.env || cp deploy/.env.example deploy/.env
bash deploy/monitoring/check.sh
bash deploy/validate_compose.sh
python3 deploy/monitoring/smoke_test.py
```

#### CI 및 자동 배포 동작
- **경로 감지**: 문서만 변경하면 빌드·테스트·배포를 건너뛰며, 앱 이미지 빌드 입력 변경 시 `deploy` 잡이 GitHub Environments(`dev` / `prod`)와 Tailscale SSH 키 인증을 통해 홈서버(`~/dev`)와 운영 앱 서버(`~/prod`)에 해당 커밋 SHA 이미지로 자동 배포합니다.
- **기반 출처**: [springboot-kotlin-initial-template](https://github.com/wingwogus/springboot-kotlin-initial-template)의 `auth-kakao-sdk-oidc-app` 브랜치를 바탕으로 공통 기반을 분리했습니다.

</details>

---

## 기준 문서

| 문서 | 내용 |
| --- | --- |
| [PRD](docs/PRD.md) | 제품 범위 · 우선순위 · 도메인 · 공통 정책 |
| [개발 규칙](docs/GROUND_RULES.md) | 작업 순서 · 구현 · 검증 · 완료 조건 |
| [인증 Spec](docs/specs/auth.md) / [회원 탈퇴](docs/specs/member-withdrawal.md) | 로그인 · 약관 · 프로필 · 가입 완료 · 세션 · 탈퇴 |
| [온보딩 Spec](docs/specs/onboarding.md) / [로그인·온보딩 API](docs/specs/login-onboarding-api.md) | 번치 생성 · 초대 발급 · 참여 · 웹 초대장 · 확정 계약 |
| [공통 금칙어 검사 계약](docs/specs/profanity.md) | 금칙어 사전 구조 · 검사 시점 · 오류 계약 |
| [번치 Spec 색인](docs/specs/bunch.md) | 번치 홈 · 프로필 · 역할/Stage · 소셜 · 삭제 |
| [번들 Spec](docs/specs/bundle.md) / [번들 API 계약](docs/specs/bundle-api.md) | 번들 생성 · CRDT/STOMP 공동 편집 · 발행 프로토콜 |
| [제목 CRDT](docs/specs/bundle-title-crdt.md) / [실시간 편집 상태](docs/specs/bundle-realtime-107.md) | 글자 단위 병합 · 비독점 presence · 재연결 복구 |
| [발행본 상세·원자적 수정](docs/specs/published-bundle-edit.md) | 발행 사진 · 참여자 표시 · OWNER 일괄 저장 · 삭제 |
| [사진함 기반 계약](docs/specs/photo-foundation.md) / [업로드 계약](docs/specs/photo-box.md) | ImageAsset · Photo · 공동 업로더 · 중복 병합 |
| [피드 6장 색인](docs/specs/feed.md) / [피드 API](docs/specs/feed-api.md) | 두 구간 keyset · 카드 배치 · 공통 접근 · 운영 숨김 |
| [좋아요](docs/specs/feed-likes.md) · [댓글](docs/specs/feed-comments.md) · [신고](docs/specs/feed-reports.md) | 번치 좋아요 · 개인 댓글/답글 · 신고 한도 · 알림 |
| [번들 위치](docs/specs/bundle-locations.md) · [장소 콕](docs/specs/pinned-places.md) | 장소 입력 · 동시 편집 · 번치 공동 핀 |
| [광고](docs/specs/feed-ads.md) · [멤버 프로필](docs/specs/member-social-profile.md) | 요청별 랜덤 · 개인 숨김 · 참여 번치 프로필 |
| [알림 Spec](docs/specs/notification.md) · [푸시 Spec](docs/specs/push.md) | 앱 내 알림 · APNs 푸시 · 기기/수신 설정 |
| [Admin 인증](docs/specs/admin-auth.md) · [이용 정지 관리](docs/specs/admin-suspension-management.md) | 관리자 인증 · 신고 조치 · 이용 정지/해제 |
| [비동기 작업 처리 계약](docs/specs/async-processing.md) | `async_jobs` 작업 기록 · 점유 · 재시도 |
| [모니터링 Spec](docs/specs/monitoring.md) / [배포 안내](deploy/README.md) | 로그 · 메트릭 · Discord 알림 · 서버 운영 준비 |
| [협업 규칙](CONTRIBUTING.md) / [AI 지침](AGENTS.md) | 브랜치 · 커밋 · PR 규칙 및 에이전트 작업 원칙 |
