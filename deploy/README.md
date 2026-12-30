# 서버 배포 및 분리·전환 안내

서버 3분리(운영 앱 서버 · 운영 DB 서버 · N100 홈서버 개발 환경)와 Tailscale + SSH 키 자동 배포를
기준으로 구성·이전·검증 절차를 정리한다.

- 서버 배치·네트워크 경계: [환경 계약](../docs/operations/environments.md)
- 무중단 블루그린 동작·복구: [블루그린 계약](../docs/operations/deployment.md) · [블루그린 실행 안내](blue-green/README.md)

## 디렉터리 구조

```text
deploy/
├── compose.yaml               # 운영 앱 서버 (~/prod, project: bunch)
├── .env.example               # 운영 앱 서버 환경 변수 템플릿
├── validate_compose.sh        # 분리 Compose 템플릿·바인딩 검증 스크립트
├── db/
│   ├── compose.yaml           # 운영 DB 서버 (~/db, project: bunch-db)
│   ├── .env.example           # 운영 DB 서버 환경 변수 템플릿 (DB_BIND_IP 필수)
│   └── pg_hba.conf.example    # 운영 앱 서버 VPC IP(hostssl) 제한 예시
├── dev/
│   ├── compose.yaml           # N100 홈서버 개발 환경 (~/dev, project: bunch-dev)
│   └── .env.example           # 개발 서버 환경 변수 템플릿
├── blue-green/                # 무중단 Nginx 전환 스크립트·overlay·단위/smoke 테스트
├── monitoring/                # 운영 앱 Alloy·Loki·Prometheus·Grafana 설정·검증
└── profanity/                 # 외부 금칙어 사전 마운트 위치
```

서버 Compose·`.env`를 저장소 예제로 덮어쓰지 않는다. 데이터 이전·초기화·복원은 앱 배포에 포함되지 않는다.
초기화 이후 전체 `docker compose up -d`나 활성 앱의 단독 재생성은 사용하지 않는다.

---

## (A) Tailscale ACL · OAuth Client · 서버 `sshd` 하드닝

1. **Tailscale 태그 및 ACL 설정**
   Tailscale Admin Console → **Access controls**에서 아래 태그 소유자와 최소 권한 ACL을 구성한다.
   - `tag:bunch-ci-dev` → `tag:bunch-dev-app:22`만 허용 (홈서버 개발 배포 전용)
   - `tag:bunch-ci-prod` → `tag:bunch-prod-app:22`만 허용 (운영 앱 배포 전용)
   - 운영자(`autogroup:admin`) → 운영/개발/DB 서버 SSH(`22`) 허용 (DB 관리는 SSH 포트포워딩 사용)

   ```jsonc
   {
     "tagOwners": {
       "tag:bunch-ci-dev": ["autogroup:admin"],
       "tag:bunch-ci-prod": ["autogroup:admin"],
       "tag:bunch-dev-app": ["autogroup:admin"],
       "tag:bunch-prod-app": ["autogroup:admin"],
       "tag:bunch-prod-db": ["autogroup:admin"]
     },
     "acls": [
       { "action": "accept", "src": ["autogroup:admin"], "dst": ["tag:bunch-dev-app:22", "tag:bunch-prod-app:22", "tag:bunch-prod-db:22"] },
       { "action": "accept", "src": ["tag:bunch-ci-dev"], "dst": ["tag:bunch-dev-app:22"] },
       { "action": "accept", "src": ["tag:bunch-ci-prod"], "dst": ["tag:bunch-prod-app:22"] }
     ]
   }
   ```

2. **각 호스트 Tailscale 연결**
   - 운영 앱 서버: `sudo tailscale up --advertise-tags=tag:bunch-prod-app`
   - 운영 DB 서버: `sudo tailscale up --advertise-tags=tag:bunch-prod-db`
   - N100 개발 서버: `sudo tailscale up --advertise-tags=tag:bunch-dev-app`
   - 각 노드의 `100.x.y.z` Tailscale IP를 기록하고, 필요하면 Key expiry를 비활성화한다.

3. **Tailscale OAuth Client 생성**
   Tailscale Admin Console → **Settings → OAuth clients**에서 환경별로(또는 두 태그를 분리 지정해)
   **Auth Keys (`write`)** 권한만 부여한 OAuth Client를 발급한다.
   - `dev`용 OAuth Client에는 `tag:bunch-ci-dev`만 허용한다.
   - `prod`용 OAuth Client에는 `tag:bunch-ci-prod`만 허용한다.

4. **서버 `sshd` · 방화벽 하드닝 (비밀번호 로그인 차단)**
   대상 서버(`prod-app`, `prod-db`, `dev-app`)에 SSH 키 접속을 먼저 확인한 뒤 아래를 적용한다.

   ```bash
   sudo tee /etc/ssh/sshd_config.d/99-bunch-hardening.conf >/dev/null <<'EOF'
   PasswordAuthentication no
   KbdInteractiveAuthentication no
   ChallengeResponseAuthentication no
   PermitRootLogin no
   PubkeyAuthentication yes
   EOF
   sudo sshd -t && sudo systemctl reload ssh

   # 공인 인터페이스 22번 포트는 차단하고 Tailscale 인터페이스(tailscale0)에서만 22 허용
   sudo ufw allow in on tailscale0 to any port 22 proto tcp
   sudo ufw deny 22/tcp
   ```
   - 가비아 콘솔 보안그룹/방화벽에서도 운영 DB 서버의 `5432`·`6379`가 외부에 열리지 않도록
     VPC 내부 서브넷(`10.0.0.0/24` 등)과 운영 앱 서버 사설 IP만 허용한다.

---

## (B) GitHub Environments (`dev`, `prod`) 및 SSH 키 등록

1. **환경별 전용 `ed25519` 배포 키 생성 및 등록** (로컬 안전 경로에서 1회 생성 후 파일 삭제):

   ```bash
   ssh-keygen -t ed25519 -N '' -C 'bunch-ci-dev' -f /tmp/bunch_ci_dev
   ssh-keygen -t ed25519 -N '' -C 'bunch-ci-prod' -f /tmp/bunch_ci_prod
   # 각 서버의 ~/.ssh/authorized_keys 에 .pub 공개키를 추가 (권한 700 ~/.ssh, 600 authorized_keys)
   ```

2. **`known_hosts` 고정 값 추출** (Tailscale이 연결된 머신에서 대상 호스트의 `100.x.y.z` 지정, 비표준 포트는 `-p <SSH_PORT>` 추가):

   ```bash
   ssh-keyscan -t ed25519 <SERVER_TAILSCALE_IP>
   # SSH_PORT가 22가 아닌 경우: ssh-keyscan -p <SSH_PORT> -t ed25519 <SERVER_TAILSCALE_IP>
   ```

3. **GitHub Repository Settings → Environments**에 `dev` · `prod` 두 환경을 만들고 아래 항목을 등록한다.
   (`prod` 환경에는 필요 시 Deployment branches = `main` 제한과 승인자를 설정한다.)

   | 구분 | 이름 | `dev` (홈서버) | `prod` (가비아 운영 앱 서버) |
   | --- | --- | --- | --- |
   | Secret | `TS_OAUTH_CLIENT_ID` | `tag:bunch-ci-dev` OAuth Client ID | `tag:bunch-ci-prod` OAuth Client ID |
   | Secret | `TS_OAUTH_SECRET` | `tag:bunch-ci-dev` OAuth Secret | `tag:bunch-ci-prod` OAuth Secret |
   | Secret | `SSH_HOST` | N100 서버 Tailscale IP (`100.x.y.z`) | 운영 앱 서버 Tailscale IP (`100.x.y.z`) |
   | Secret | `SSH_USER` | 홈서버 SSH 계정(예: `bunch`) | 운영 서버 SSH 계정(예: `bunch`) |
   | Secret | `SSH_PRIVATE_KEY` | `/tmp/bunch_ci_dev` 전체 내용 | `/tmp/bunch_ci_prod` 전체 내용 |
   | Secret | `SSH_KNOWN_HOSTS` | `ssh-keyscan` 출력 한 줄 | `ssh-keyscan` 출력 한 줄 |
   | Variable | `SSH_PORT` | `22` (생략 시 기본 `22`) | `22` (생략 시 기본 `22`) |

   등록 후 기존 repository-level `SSH_HOST` / `SSH_USER` / `SSH_PASSWORD` 비밀은 제거한다.

---

## (C) 운영 DB 서버 분리 마이그레이션 절차 (가비아 gCloud VPC)

1. **운영 DB 서버(`~/db`) 초기 준비**
   - `deploy/db/compose.yaml`, `deploy/db/.env.example` → `~/db/.env`,
     `deploy/db/pg_hba.conf.example` → `~/db/pg_hba.conf` 복사.
   - `~/db/.env`의 `DB_BIND_IP`를 DB 서버의 **가비아 VPC 사설 IP**로 설정하고 강력한 `POSTGRES_PASSWORD`, `REDIS_PASSWORD`를 입력한다.
   - `~/db/pg_hba.conf`의 `<PROD_APP_VPC_IP>`를 **운영 앱 서버의 가비아 VPC 사설 IP**로 바꾼다.
   - PostgreSQL용 자체 서명 TLS 인증서 발급 (Docker `postgres:16` 컨테이너의 `postgres` UID/GID `999:999` 기준):

     ```bash
     mkdir -p ~/db/certs
     openssl req -new -x509 -days 1825 -nodes \
       -subj "/CN=bunch-prod-db" \
       -out ~/db/certs/server.crt -keyout ~/db/certs/server.key
     sudo chown 999:999 ~/db/certs/server.crt ~/db/certs/server.key
     chmod 600 ~/db/certs/server.key
     chmod 644 ~/db/certs/server.crt
     ```

   - DB 서버 먼저 기동 후 앱용 계정·DB 생성 (`pg_hba.conf`의 `local all all scram-sha-256` 적용 상태이므로 컨테이너 내부 환경 변수의 `POSTGRES_PASSWORD`를 사용한다):

     ```bash
     cd ~/db
     docker compose up -d --wait
     # 운영 앱 서버의 DB_USERNAME / DB_PASSWORD와 동일한 계정·DB를 생성
     docker compose exec -T postgres sh -c \
       'PGPASSWORD="$POSTGRES_PASSWORD" psql -U "$POSTGRES_USER" -c "CREATE ROLE bunch WITH LOGIN PASSWORD '\''CHANGE_BUNCH_DB_PASSWORD'\'';"'
     docker compose exec -T postgres sh -c \
       'PGPASSWORD="$POSTGRES_PASSWORD" createdb -U "$POSTGRES_USER" -O bunch bunch'
     ```

2. **기존 운영 데이터 이관 (짧은 점검 창 권장)**
   - 기존 운영 앱 서버(`~/prod`)에서 앱(`app` / `app_green`)만 중지해 쓰기 경합을 막는다 (`cloudflared` 또는 점검 페이지 유지).
   - 기존 운영 DB에서 논리 백업(`pg_dump -Fc`) 생성 후 Tailscale/VPC로 새 DB 서버에 복원(`pg_restore`):

     ```bash
     # 기존 운영 앱 서버
     docker exec -i "$(docker compose -f ~/prod/compose.yaml ps -q postgres)" \
       pg_dump -U bunch -Fc bunch > /tmp/bunch-prod.dump

     # 새 운영 DB 서버로 복사 후 복원
     cat /tmp/bunch-prod.dump | docker compose -f ~/db/compose.yaml exec -T postgres sh -c \
       'PGPASSWORD="$POSTGRES_PASSWORD" pg_restore -U "$POSTGRES_USER" -d bunch --no-owner --role=bunch'
     ```

   - Redis(`appendonly.aof` / `dump.rdb`)는 기존 `bunch-prod-redis-data` 볼륨을 복사하거나,
     공백 상태로 시작해 기존 사용자/관리자가 재로그인하도록 안내한다(세션·Rate Limit만 저장).
3. **운영 앱 서버(`~/prod`) 전환**
   - `deploy/compose.yaml`을 `~/prod/compose.yaml`에 반영(로컬 `postgres`/`redis` 제거).
   - `~/prod/.env`에 `DB_URL=jdbc:postgresql://<DB_VPC_IP>:5432/bunch?sslmode=require`,
     `REDIS_HOST=<DB_VPC_IP>`, `REDIS_PORT=6379`, `REDIS_PASSWORD`, `REDIS_SSL_ENABLED=false`,
     `JAVA_TOOL_OPTIONS='-Xms512m -Xmx1024m'`를 설정한다.
   - `python3 ~/bunch-deploy/blue-green/deploy.py deploy` 또는 초기 기동 후 공개 API(`/actuator/health` 내부 확인, 로그인, R2, WebSocket)와 Grafana 수집을 확인한다.
   - 이관이 안정화되면 기존 운영 서버의 로컬 `postgres`/`redis` 컨테이너와 `bunch-prod-*` 구 볼륨을 정리하고,
     새 DB 서버에 `cron` + `pg_dump` 오프사이트 백업(R2 별도 버킷 등)을 설정한다.

---

## (D) N100 Ubuntu 홈서버 개발 환경(`~/dev`) 이전 절차

1. **호스트 준비**: Ubuntu `linux/amd64`에 Docker Engine + Compose v2, Tailscale(`tag:bunch-dev-app`), `sshd` 하드닝 적용.
2. **디렉터리 구성**: `~/dev`에 `deploy/dev/compose.yaml` → `compose.yaml`, `deploy/dev/.env.example` → `.env`, `deploy/profanity/` 준비.
   - `~/dev/.env`에는 `SPRING_PROFILES_ACTIVE=dev`, `JAVA_TOOL_OPTIONS='-Xms256m -Xmx512m'`, 개발용 R2(`bunch-dev`)·OAuth·`dev.bunch.kr` Tunnel 토큰을 입력한다.
   - Cloudflare Tunnel(`dev.bunch.kr`)을 사용하므로 공유기 포트포워딩·DDNS 설정은 필요 없다.
3. **개발 DB 생성 및 기존 개발 데이터 이전**:

   ```bash
   cd ~/dev
   docker compose up -d --wait postgres redis
   docker compose exec -T postgres psql -U postgres -c "CREATE ROLE bunch WITH LOGIN PASSWORD 'CHANGE_DEV_BUNCH_DB_PASSWORD';"
   docker compose exec -T postgres createdb -U postgres -O bunch bunch
   # 필요 시 기존 가비아 ~/dev Postgres 덤프(pg_dump -Fc)를 동일하게 pg_restore
   ```

4. **블루그린 최초 도입**:
   `deploy/blue-green/README.md` 순서대로 `~/bunch-deploy` 배치 → `app` 기동 → `deploy.py init` →
   Cloudflare Zero Trust에서 `dev.bunch.kr` 대상을 `http://nginx:8080`으로 확인 → `touch ~/dev/.blue-green/tunnel-ready`.
5. **기존 가비아 `~/dev` 중지**: 홈서버 응답과 GitHub `dev` 푸시 자동 배포가 확인되면 가비아 서버의 `~/dev` 스택을 내린다.

---

## (E) 향후 AWS(EC2 + RDS / ElastiCache) 전환 체크리스트

1. **AWS DB 준비**: VPC 프라이빗 서브넷에 RDS PostgreSQL 16 + ElastiCache Redis 7 생성 (EC2 보안 그룹만 5432/6379 인바운드 허용).
2. **데이터 이전**: 가비아 `~/db`의 PostgreSQL `pg_dump`/`pg_restore`로 RDS 이전.
3. **운영 앱 서버(`EC2 ~/prod`) 설정 교체**:
   - `DB_URL=jdbc:postgresql://<RDS_ENDPOINT>:5432/bunch?sslmode=require`
   - `REDIS_HOST=<ELASTICACHE_ENDPOINT>`, `REDIS_PORT=6379`, `REDIS_PASSWORD=<AUTH_TOKEN>`,
     `REDIS_SSL_ENABLED=true` (ElastiCache 전송 중 암호화 활성화 시)
   - EC2에 Tailscale(`tag:bunch-prod-app`) 연결 후 GitHub `prod` Environment의 `SSH_HOST` · `SSH_KNOWN_HOSTS` · `SSH_PRIVATE_KEY` 갱신.

---

<a id="profanity-dictionary"></a>

## 금칙어 사전

기존 사전 마운트와 환경 경로를 유지한다. 사전 파일은 같은 디렉터리의 임시 파일로 준비한 뒤
원자 교체하고 블루그린 deploy로 앱을 다시 기동한다. 형식·동작은
[금칙어 사전 안내](../docs/specs/common/profanity.md)를 따른다.

## 로컬 검증

운영 `.env`나 웹훅을 사용하지 않는다. 아래 파일이 이미 있으면 테스트용 예제인지 확인한 뒤 실행한다.

```bash
test -f deploy/.env || cp deploy/.env.example deploy/.env
bash deploy/monitoring/check.sh
bash deploy/validate_compose.sh
python3 deploy/monitoring/smoke_test.py
python3 -m unittest discover -s .github/scripts/tests -p test_deploy_image.py -v
python3 -m unittest discover -s deploy/blue-green -p test_deploy.py -v
python3 deploy/blue-green/smoke_test.py
```

모니터링 smoke는 격리된 Loki·Prometheus·Grafana와 로컬 HTTP stub을 사용한다.
Alloy의 실제 로그 수집·공개 Tunnel·운영 Discord 수신·실제 Tailscale/VPC 연결은 별도 확인한다.

## 기획 대시보드 최초 서버 적용

`bunch-product` 대시보드를 운영(`~/prod`) Grafana에서 조회하려면 PostgreSQL 읽기 전용 계정과 환경 변수를 한 번 준비한 뒤 Grafana만 무중단 재생성한다.

1. `~/prod` PostgreSQL에 읽기 전용 계정을 생성한다(`\password grafana_reader`에는 `~/prod/.env`의 `GRAFANA_DB_PASSWORD`와 같은 값을 입력).

```bash
cd ~/prod
docker compose exec postgres psql -h 127.0.0.1 -U postgres -d postgres -W
```

```sql
CREATE USER grafana_reader;
\password grafana_reader
ALTER USER grafana_reader SET default_transaction_read_only = on;
ALTER USER grafana_reader SET statement_timeout = '5s';
GRANT CONNECT ON DATABASE bunch TO grafana_reader;
\connect bunch
GRANT USAGE ON SCHEMA public TO grafana_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO grafana_reader;
ALTER DEFAULT PRIVILEGES FOR ROLE bunch IN SCHEMA public GRANT SELECT ON TABLES TO grafana_reader;
\quit
```

2. `~/prod/.env`에 `GRAFANA_DB_NAME=bunch`, `GRAFANA_DB_USER=grafana_reader`, `GRAFANA_DB_PASSWORD`를 추가한다.
3. 저장소의 `deploy/monitoring/grafana/` 변경 파일을 `~/prod/monitoring/grafana/`에 반영한 뒤 Grafana 컨테이너만 재생성한다.

```bash
cd ~/prod
docker compose config --quiet
docker compose up -d --no-deps --force-recreate grafana
```
