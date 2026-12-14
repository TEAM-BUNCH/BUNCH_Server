# 서버 배포 실행

기존 서버의 Compose·`.env`·DB·Redis를 사용한다. 개발·운영 경로와 데이터 구분은
[환경 계약](../docs/specs/environments.md), 앱 배포 동작은
[블루그린 계약](../docs/specs/blue-green-deployment.md)을 따른다.

## 개발·운영 배포

최초 Nginx 기동·Tunnel 전환·모니터링 적용은 [블루그린 안내](blue-green/README.md)를 따른다.
도입 후 앱 이미지 빌드 입력이 바뀐 dev/main push는 latest와 전체 SHA 이미지를 게시하고
각각 `~/dev`·`~/prod`의 비활성 슬롯을 해당 실행의 커밋 SHA 이미지로 전환한다. 두 환경의 Nginx는 분리한다.
배포 코드·테스트만 바뀌면 검증만 수행한다. 문서만 바뀐 커밋은 서버에 자동 배포하지 않는다.
수동 deploy·rollback·SHA 복구 명령도 위 안내를 사용한다.

서버 Compose·`.env`를 저장소 예제로 덮어쓰지 않는다. 데이터 이전·초기화·복원은 앱 배포에 포함되지 않는다.
초기화 이후 전체 `docker compose up -d`나 활성 앱의 단독 재생성은 사용하지 않는다.

<a id="profanity-dictionary"></a>

## 금칙어 사전

기존 사전 마운트와 환경 경로를 유지한다. 사전 파일은 같은 디렉터리의 임시 파일로 준비한 뒤
원자 교체하고 블루그린 deploy로 앱을 다시 기동한다. 형식·동작은
[금칙어 사전 안내](../README.md#공통-금칙어-사전)를 따른다.

## 로컬 검증

운영 `.env`나 웹훅을 사용하지 않는다. 아래 파일이 이미 있으면 테스트용 예제인지 확인한 뒤 실행한다.

```bash
test -f deploy/.env || cp deploy/.env.example deploy/.env
bash deploy/monitoring/check.sh
python3 deploy/monitoring/smoke_test.py
python3 -m unittest discover -s deploy/blue-green -p test_deploy.py -v
python3 deploy/blue-green/smoke_test.py
```

모니터링 smoke는 격리된 Loki·Prometheus·Grafana와 로컬 HTTP stub을 사용한다.
Alloy의 실제 로그 수집·공개 Tunnel·운영 Discord 수신은 별도 확인한다.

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
