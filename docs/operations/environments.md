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
  [블루그린 계약](deployment.md)을 따른다.

## Android FCM 활성화와 롤백 (#360)

아래는 서버별 설정 예시다. 두 환경은 DB·Redis·Firebase 프로젝트·서비스 계정을 공유하지 않는다.
기존 APNs 설정과 환경별 `PUSH_DEVICE_ENCRYPTION_KEY`는 유지한다. 빈 값은 실제 자격 증명이 아니다.

| 변수 | dev 예시 | prod 예시 |
| --- | --- | --- |
| FCM_ENABLED | false | false |
| FCM_ENVIRONMENT | SANDBOX | PRODUCTION |
| FCM_PROJECT_ID | bunch-example-dev | bunch-example-prod |
| FCM_CLIENT_EMAIL | 비워 둠 | 비워 둠 |
| FCM_PRIVATE_KEY | 비워 둠 | 비워 둠 |

승인 후 환경별 비밀 저장소에서 해당 프로젝트의 전송 전용 서비스 계정 이메일과 RSA PKCS#8 DER의 Base64를 주입한다.
요청에 포함된 프로젝트나 endpoint는 쓰지 않는다. [OAuth 인증](https://firebase.google.com/docs/cloud-messaging/auth-server)은
Google 토큰 endpoint와 FCM HTTP v1에만 HTTPS로 연결한다. 키·토큰·요청 원문을 로그에 남기지 않는다.

### 배포 순서

1. 구버전은 플랫폼을 조회하지 않는다. Android 대상이 hex로 보이면 APNs로 보내거나 잘못 무효화할 수 있다.
   **구버전과 공존하는 동안 양쪽 모두 FCM_ENABLED=false를 유지**한다. Android 앱의 등록 요청도 열지 않는다.
2. V81을 적용하고 새 버전을 배포한다. 기존 행과 구버전 INSERT의 기본값은 APNS다. 인덱스 교체 중 테이블 잠금에 유의한다.
   iOS 등록·대기 발송을 확인한다. 라우팅 전환 후에도 남은 구버전 인스턴스와 스케줄러를 종료하고 자동 복귀 대상까지 확인한다.
3. **모든 실행·자동 복구 이미지가 V81과 provider를 이해할 때만** dev에서 설정과 등록을 켠다.
   실제 Android 권한·채널, 토큰 갱신, 전경·배경·종료 수신과 탭 복귀, 계정 교체를 #362에서 검증한 뒤 prod를 별도 승인한다.
   기기 등록과 발송을 끄려면 모든 인스턴스에서 false로 되돌린다. 기존 기기와 미전송 작업은 남는다.

### 구버전 복귀 조건

일반 복구는 provider를 아는 이미지로 한다. **플래그만 꺼서 구버전으로 복귀하면 안 된다.**
기기가 하나라도 남으면 기존 writer가 Android 작업을 다시 만든다. 구버전이 꼭 필요하면 다음 절차를 따른다.

1. Android 등록 유입을 막고 모든 인스턴스에서 기능을 끈다. 작업 생성자·워커와 진행 중인 요청을 모두 정지·종료한다.
2. 별도 승인된 유지보수 창에서만 아래와 같이 Android 미전송 작업을 취소하고 기기를 해제한다.
   재활성화 때 앱 재등록이 필요하다. 중단·취소·재등록을 허용할 수 없다면 구버전 복귀를 금지한다.
3. 같은 트랜잭션에서 두 건수가 모두 0인지 확인한 뒤에만 커밋하고, 아니면 롤백한다.
   쓰기를 계속 차단한 상태에서 구버전 기동 전 다시 확인한다. V81과 iOS 작업은 유지한다.

```sql
BEGIN;
LOCK TABLE push_devices, push_jobs IN SHARE ROW EXCLUSIVE MODE;
UPDATE push_jobs j SET status = 'CANCELLED', last_error_code = 'FcmRollback'
FROM push_devices d
WHERE j.device_id = d.id AND d.provider <> 'APNS' AND j.status = 'PENDING';

SELECT count(*) FROM push_jobs j JOIN push_devices d ON d.id = j.device_id
WHERE d.provider <> 'APNS' AND j.status = 'PENDING';
-- 위 결과가 0일 때만 진행한다. FK가 삭제한 기기의 job.device_id를 NULL로 바꾼다.
DELETE FROM push_devices WHERE provider <> 'APNS';
SELECT count(*) FROM push_devices WHERE provider <> 'APNS';
-- 두 결과가 모두 0이면 COMMIT, 그 외에는 ROLLBACK.
```
