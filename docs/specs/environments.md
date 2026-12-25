# 개발·운영 환경 (#212)

운영 앱 서버, 운영 DB 서버, 개발 서버를 3개 호스트로 분리해 운영한다.
기존 단일 가비아 서버에서 운영하던 개발·운영·데이터 서비스를 역할별로 분리하며,
향후 가비아 비용 소진 후 AWS(EC2 + RDS/ElastiCache)로 이전할 때도 같은 애플리케이션 계약과
블루그린 배포 경로를 유지한다.

| 구분 | 개발 서버 | 운영 앱 서버 | 운영 DB 서버 |
| --- | --- | --- | --- |
| 위치·아키텍처 | 홈서버 (Intel N100 · Ubuntu · `linux/amd64`) | 가비아 gCloud → 향후 AWS EC2 | 가비아 gCloud VPC → 향후 AWS RDS / ElastiCache |
| 브랜치·환경 | `dev` (`dev` Environment) | `main` (`prod` Environment) | 수동 구성 (`~/db`) |
| 작업 경로·프로젝트 | `~/dev` · `bunch-dev` | `~/prod` · `bunch` | `~/db` · `bunch-db` |
| Compose 원본 | `deploy/dev/compose.yaml` | `deploy/compose.yaml` | `deploy/db/compose.yaml` |
| 포함 서비스 | `postgres`, `redis`, `app`/`app_green`, `nginx`, `cloudflared` | `app`/`app_green`, `nginx`, `cloudflared`, 모니터링(`alloy`, `loki`, `prometheus`, `grafana`) | `postgres:16`, `redis:7` |
| 볼륨 | `bunch-dev-pgdata`, `bunch-dev-redis-data` | `alloydata`, `lokidata`, `prometheusdata`, `grafanadata` | `bunch-prod-pgdata`, `bunch-prod-redis-data` |
| R2 버킷 | `bunch-dev` | `bunch-prod` | 해당 없음 |
| API·WebSocket | `dev.bunch.kr` (홈서버 Tunnel) | `api.bunch.kr` (운영 Tunnel) | 공개 안 함 |

## 네트워크·보안 경계

- **개발 서버 독립 운영**: 홈서버 개발 환경은 로컬 Docker 네트워크 내부 `postgres`·`redis`를
  독립 사용한다. 운영 DB 서버를 외부에 노출하지 않으며 스키마 정합성은 Flyway로 맞춘다.
  호스트에 API·DB·Redis·관리 포트를 게시하지 않는다.
- **운영 앱 ↔ 운영 DB VPC 통신**: 운영 DB 서버는 가비아 VPC 사설 IP(`DB_BIND_IP`)에만
  `5432`·`6379` 포트를 바인딩하고 `0.0.0.0` 또는 공인 IP에는 바인딩하지 않는다.
  - PostgreSQL은 `ssl=on`, `password_encryption=scram-sha-256`과 `pg_hba.conf`를 통해
    운영 앱 서버의 VPC 사설 IP(`hostssl`)만 허용하며, 앱은 `sslmode=require`로 접속한다.
  - Redis는 `--requirepass "$REDIS_PASSWORD"` 인증을 강제하고 앱은 `REDIS_PASSWORD`와
    `REDIS_SSL_ENABLED`(가비아 VPC 평문 `false`, 관리형 TLS 사용 시 `true`)로 접속한다.
- **기존 환경 변수 유지**: 양쪽의 기존 APNs 설정·푸시 기기 토큰 암호화 키와 각 환경의
  독립 R2 자격 증명은 유지한다. 소셜 로그인 앱·번들 분리는 보류한다.
- **모니터링 분리**: 운영 앱 서버(`~/prod`)만 Alloy·Loki·Prometheus·Grafana를 실행하며
  Grafana는 기존 운영 Tunnel을 사용한다. 개발 앱은 Docker 로그와 내부 health로 확인한다.

## 배포·AWS 전환 경계

- GitHub Actions는 `dev`/`main` push에서 검증한 이미지를 GHCR에 `latest`와 전체 커밋 SHA 태그로
  게시한다. `deploy` 잡은 GitHub Environments(`dev`/`prod`)로 분리되어 Tailscale ephemeral
  node(`tag:bunch-ci-dev`/`tag:bunch-ci-prod`)에 연결한 뒤 전용 `ed25519` SSH 키와 `known_hosts` 고정으로
  각 서버의 `~/dev`·`~/prod`를 해당 커밋 SHA 이미지로 블루그린 전환한다.
- AWS 이전 시 운영 앱 서버는 EC2 `~/prod`로 옮기고 `.env`의 `DB_URL`(RDS + `sslmode=require`),
  `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `REDIS_SSL_ENABLED` 및 `prod` Environment의
  Tailscale/SSH 비밀만 갱신한다.
- 상세 구축·이전·복구 절차는 [배포 안내](../../deploy/README.md)와
  [블루그린 계약](blue-green-deployment.md)을 따른다.
