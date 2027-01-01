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

## 공통 FCM 활성화와 롤백 (#360)

dev/prod는 DB·Redis와 FCM_ENVIRONMENT를 분리한다. Firebase 프로젝트 하나를 함께 사용할 수 있다.
이때 서버 환경 구분만으로 Firebase에서 잘못 등록된 다른 환경의 FID 발송을 막을 수 없고 할당량도 공유한다.
앱 빌드별 서버 주소와 환경 매핑을 확인하고, 개별 회수와 감사를 위해 환경별 전송 계정·키 분리를 권장한다.
기존 APNs 설정과 환경별 `PUSH_DEVICE_ENCRYPTION_KEY`는 유지한다. 빈 값은 실제 자격 증명이 아니다.

| 변수 | dev 예시 | prod 예시 |
| --- | --- | --- |
| FCM_ENABLED | false | false |
| FCM_ENVIRONMENT | SANDBOX | PRODUCTION |
| FCM_PROJECT_ID | bunch-example | bunch-example |
| FCM_CLIENT_EMAIL | 비워 둠 | 비워 둠 |
| FCM_PRIVATE_KEY | 비워 둠 | 비워 둠 |

승인 후 환경별 비밀 저장소에서 해당 프로젝트의 전송 전용 서비스 계정 이메일과 RSA PKCS#8 DER의 Base64를 주입한다.
요청에 포함된 프로젝트나 endpoint는 쓰지 않는다. [OAuth 인증](https://firebase.google.com/docs/cloud-messaging/auth-server)은
Google 토큰 endpoint와 FCM HTTP v1에만 HTTPS로 연결한다. 키·토큰·요청 원문을 로그에 남기지 않는다.

### 배포 순서

1. dev/prod 각각 iOS와 Android 앱을 같은 환경의 프로젝트에 연결한다. iOS용 Firebase Console의
   [APNs 인증 키 연결](https://firebase.google.com/docs/cloud-messaging/ios/client)은 별도 작업이다.
   기존 서버의 APNs 키만으로 Firebase가 전송할 수 없다. 구버전 앱을 위한 서버 APNs 설정은 그대로 둔다.
2. 양 슬롯 모두 FCM_ENABLED=false 상태로 V81과 V82를 적용한다. 기존 행과 구버전 INSERT는 APNS다.
   V81은 인덱스를 교체하므로 잠금에 유의한다. V81 시험판을 따로 썼다면 먼저 워커와 등록을 정지한다.
   FCM_FID는 FCM_ANDROID로 이관한다. FCM_TOKEN이 있으면 V82는 실패하며 데이터는 보존된다.
   이 경우 자동 삭제하거나 FID로 바꾸지 말고 전환 계획을 별도 검토한다.
3. **구버전 서버 공존 중에는 어느 슬롯에서도 FCM을 켜지 않는다.** 구버전은 FID를 APNs 대상으로 오인하거나
   기존 PUT으로 FCM 등록을 덮어쓸 수 있다. 직접 APNs 등록과 대기 작업을 확인하고 구버전 서버·워커를 종료한다.
   실행 및 자동 복구 이미지 모두 V82와 두 FCM 플랫폼을 지원해야 한다.
4. dev에서 먼저 FCM을 켜고 신규 네이티브 앱을 배포한다. iOS는 기존 설치 UUID를 보존하며 직접 APNs PUT을 중단한다.
   기존 배포 앱은 직접 APNs를 계속 쓴다. FCM 전환 시 같은 설치에 두 번 보내거나 이전 대기를 재생하지 않는다.
   두 OS의 권한·채널·FID 회전·전경·배경·종료·탭 복귀와 iOS 업데이트 전후 단일 수신을 실기기로 확인한다.
   검증 후 prod를 별도 승인한다. 원격 설정만으로 앱의 APNs 등록이 FID로 변환되지 않는다.

### FCM을 켠 상태에서 슬롯 복구

설정 변경 시 두 슬롯을 현재 설정으로 순차 재생성한다. 이전 설정으로 만든 슬롯이 하나라도 남아 있으면
인자 없는 rollback을 금지한다. [배포 도구](../../deploy/blue-green/deploy.py)는 이 경우 기존 컨테이너를
start만 하므로 .env를 바꿔도 FCM이 꺼진 채 복귀할 수 있다. 자동 복구 대상에도 같은 기준을 적용한다.

대상 환경의 Compose 디렉터리에서 V82 호환성과 게시 여부를 확인한 **전체 40자리 소문자 SHA**로
`python3 ~/bunch-deploy/blue-green/deploy.py rollback --sha <검증한-SHA>`를 실행하면
현재 설정으로 반대 슬롯을 재생성한다. 전환 후 다음 항목을 확인하기 전에 복구 완료로 판단하지 않는다.

- `.blue-green/active.conf`의 활성 슬롯과 실제 실행 이미지 SHA·health가 일치한다.
- 승인된 운영자가 실행 컨테이너에서 FCM_ENABLED=true, FCM_ENVIRONMENT와 FCM_PROJECT_ID가
  대상 환경의 기대값인지 개별 비교한다. 전체 환경이나 키를 출력하지 않고 일치 여부만 기록한다.
- 해당 환경의 승인된 테스트 기기로 FID PUT 성공과 대기 작업 처리를 확인한다.
  불일치 시 등록 유입을 보류하고 올바른 설정과 SHA로 재생성한다.

### 구버전 복귀 조건

V82 지원 이미지로 복구하는 것이 기본이다. FCM을 끄면 두 플랫폼에서 FCM 등록·발송이 보류되고
직접 APNs는 계속 동작한다. 이미 전환한 iOS 기기는 이전 APNs 토큰으로 자동 복귀하지 않는다.
FCM을 비활성화해도 기존 기기의 작업은 계속 적재한다. 워커는 발송하지 않고 24시간이 지난 작업을 만료 처리한다.
**플래그만 꺼서 구버전 서버로 복귀하면 안 된다.** 남은 FCM 기기에 새 작업이 생성될 수 있다.

1. 두 플랫폼의 FCM 등록을 차단하고 모든 인스턴스에서 기능을 끈다. 생성자·워커 및 진행 중인 요청을 정지·종료한다.
2. 아래 절차는 양쪽 앱의 FCM 미전송 작업 취소와 기기 해제, 이후 재등록이 승인된 유지보수 창에서만 허용한다.
   전환한 iOS 앱이 직접 APNs로 재등록할 방법이 없거나 수신 중단을 허용할 수 없으면 구버전 복귀를 금지한다.
3. 같은 트랜잭션에서 두 건수가 모두 0인지 확인한 뒤에만 커밋하고, 아니면 롤백한다.
   쓰기를 차단한 채 구버전 기동 전 다시 확인한다. V81·V82와 직접 APNs 작업은 유지한다.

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

### 직접 APNs 호환 경로 제거 조건

기존 앱 업데이트 또는 지원 종료를 확인하고, 지원하는 모든 앱의 FID 등록·수신·탭 복귀 검증을 마친다.
직접 APNs PUT 유입이 없고 APNS 기기와 미전송·진행 중 작업이 모두 0이며 구버전 복구가 필요 없을 때만
별도 변경으로 기존 PUT·직접 발송 코드·서버 자격 증명을 제거한다. 남은 기기를 임의 삭제해 조건을 맞추지 않는다.
FCM을 통한 iOS 발송에도 Firebase 쪽 APNs 연계는 계속 필요하다.
