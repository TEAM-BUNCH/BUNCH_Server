# BUNCH 서버 인프라 운영 인수인계

2026-12-26 KST 기준 · 운영 앱, 운영 DB, 개발 홈서버를 조회하고 GitHub Actions 실행 기록과 대조했다. DB 메트릭과 Discord 전달까지 운영에서 확인했다.

## 1. 처음 보는 사람이 알아야 할 세 가지

- **운영 장애**가 발생하면 [BUNCH Overview](https://grafana.bunch.kr/d/bunch/bunch-overview)에서 앱 수집 상태를 확인하고 공개 API, 내부 앱, DB 순으로 장애 구간을 좁힌다.
- **개발 배포**는 홈서버로 간다. 가비아 앱 서버에 남은 예전 개발 디렉터리와 중지된 DB 컨테이너를 기동하지 않는다.
- **데이터 복구**는 앱 롤백과 별개다. DB 덤프는 매일 03시 예약이고 사진 원본은 R2에서 따로 관리한다. Mac의 복호화 수단을 잃으면 기존 덤프를 사용할 수 없다.

| 환경 | 호스트와 Compose 프로젝트 | 실행 위치와 역할 |
|---|---|---|
| 가비아 운영 앱 | bunch-server · bunch | ~/prod에서 Spring Boot 두 슬롯 중 하나를 서비스한다. Nginx, cloudflared, Grafana, Prometheus, Loki, Alloy가 함께 있다. |
| 가비아 운영 DB | bunch-db · bunch-db | ~/db에서 PostgreSQL 16과 Redis 7을 운영한다. DB 백업 타이머도 여기서 실행한다. |
| N100 개발 | homeserver · bunch-dev | ~/apps/bunch/dev에 앱, Nginx, cloudflared, 개발용 PostgreSQL과 Redis가 있다. ~/dev 경로로도 접근한다. |

기존 한 서버에서 개발과 운영 JVM이 동시에 뜨던 메모리 경합을 줄이고 개발 장애가 운영 데이터에 미치는 영향을 줄이기 위해 분리했다. 블루그린은 한 호스트에서 앱 버전을 전환한다. 운영 앱 호스트가 통째로 내려가면 같은 호스트의 알림도 멈출 수 있다.

## 2. 네트워크와 접속

| 목적 | 경로 | 확인할 경계 |
|---|---|---|
| 운영 요청 | api.bunch.kr → Cloudflare Tunnel → 운영 Nginx → 활성 앱 | 비인증 루트 401과 X-Bunch-Proxy 값 blue-green은 프록시 경유 근거다. 내부 health도 확인한다. |
| 개발 요청 | dev.bunch.kr → 개발 Tunnel → 홈서버 Nginx → 개발 앱 | 개발용 데이터 서비스만 사용한다. |
| 관측 | grafana.bunch.kr → Tunnel → Grafana | Prometheus는 수치, Alloy와 Loki는 로그, 제품 통계는 PostgreSQL 읽기 전용 연결을 사용한다. |
| 운영 데이터 | 운영 앱 → 가비아 VPC → PostgreSQL 5432 / Redis 6379 | PostgreSQL은 앱 출발지 hostssl과 TLS를 확인한다. Redis는 인증, 바인딩, 방화벽을 따로 확인한다. |
| 자동 배포 | GitHub Actions → Tailscale → 대상 앱 호스트의 OpenSSH | dev와 prod에 서로 다른 환경·태그를 사용한다. |
| 운영자 DB 관리 | 운영자 Mac → 운영 앱 SSH → ProxyJump → DB SSH | 앱의 DB 연결과 운영자의 SSH 경유는 용도가 다르다. |

Cloudflare Tunnel은 사용자 요청을 전달하고 Tailscale은 배포 노드와 서버를 연결한다. 홈서버의 웹 포트를 공유기에서 직접 공개할 필요가 없다. CI가 Tailscale에 접속한 뒤 배포 스크립트가 일반 SSH와 SCP를 사용한다.

기존 ACL 설계는 tag:bunch-ci-dev → tag:bunch-dev-app, tag:bunch-ci-prod → tag:bunch-prod-app의 SSH만 허용하며 tag:bunch-prod-db는 배포 대상에서 제외한다. 실제 Tailscale 정책과 가비아 방화벽 전체는 이번에 재검증하지 않았다. Redis에 앱만 접속해 있다는 관찰만으로 다른 출발지가 차단됐다고 판단하지 않는다.

운영자는 승인된 SSH 별칭과 키 인증을 사용한다. 로컬 bunch-server-ops 스킬의 scripts/connect.py에서 --target app, db, dev로 구분한다. 접속 직후 hostname, 실제 작업 경로, Compose 프로젝트를 대조한다. 호스트 키가 달라지면 확인 전까지 접속을 멈춘다. 접속 주소와 인증 자료는 인수인계 문서에 복사하지 않는다.

## 3. 배포와 원복

| 변경 | 실제 CI 동작 |
|---|---|
| dev 대상 PR | 변경 경로를 분류하고 필요한 검증을 실행한다. 이미지를 배포하지 않는다. |
| dev / main push 중 앱 빌드 입력 변경 | 빌드와 테스트 후 GHCR에 latest와 전체 커밋 SHA를 게시한다. dev는 홈서버, main은 운영 앱에 해당 실행의 SHA로 배포한다. |
| 모니터링 파일만 변경 | 관련 검증을 실행한다. 운영 Grafana 파일 반영과 규칙 로드는 별도 작업이다. |
| 문서만 변경 | 경로 판정 후 빌드·배포를 건너뛸 수 있다. |

실제 성공 기록은 [dev 실행](https://github.com/TEAM-BUNCH/BUNCH_Server/actions/runs/51498295463)과 [main 실행](https://github.com/TEAM-BUNCH/BUNCH_Server/actions/runs/50586331080)에서 changes, build, deploy 세 작업을 확인했다. 다음 배포 때는 해당 실행의 SHA와 실제 컨테이너 revision을 다시 비교한다.

1. **전환 전** 환경별 compose.yaml, 환경 파일 존재 여부, .blue-green/active.conf와 tunnel-ready를 확인한다. 모든 서비스 도메인이 Nginx로 들어오는지 확인한다. 기존 환경에서 init을 반복하지 않는다.
2. **전환 중** CI가 ~/bunch-deploy/releases 아래 SHA별 배포 도구로 비활성 슬롯을 띄운다. 준비 상태 확인 후 Nginx를 전환하고 프록시를 검증한다. 공유 latest로 배포 버전을 추정하지 않는다.
3. **전환 후** 내부 /actuator/health, 외부 응답과 프록시 헤더, Prometheus 앱 수집, 5xx 추이를 확인한다. 관리 포트 8081은 내부 전용이고 관리 프록시 Host는 localhost다. 기존 WebSocket은 재연결이 필요할 수 있다.
4. **원복** 전환 검증에 실패하면 이전 프록시 복원 여부부터 확인한다. 승인된 수동 원복은 대상 환경을 명시해 deploy.py rollback으로 직전 컨테이너를 선택한다. 다음 배포로 슬롯이 교체됐다면 게시된 전체 SHA와 --sha를 사용한다. Flyway 변경 후 이전 앱의 스키마 호환성을 먼저 검토한다.

조회 시점에는 운영과 개발 모두 app_green이 healthy였다. 슬롯 이름은 배포마다 바뀐다. Nginx 정적 설정과 모니터링 파일은 앱 이미지 배포만으로 갱신되지 않는다. 단일 파일 마운트는 호스트와 컨테이너 안에서 실제 적용 내용이 일치하는지 확인한다.

## 4. Grafana와 장애 알림

| 확인할 질문 | 대시보드 |
|---|---|
| 앱과 리소스 상태가 정상인가? | [BUNCH Overview](https://grafana.bunch.kr/d/bunch/bunch-overview) · 앱 수집, RPS, p95·p99, CPU, JVM, 디스크, 커넥션 |
| 어느 API가 느리거나 실패하는가? | [BUNCH API](https://grafana.bunch.kr/d/bunch-http/bunch-api) · 경로별 지연, 호출량, 상태 코드 |
| 어느 기능의 요청이 실패하는가? | [BUNCH Business](https://grafana.bunch.kr/d/bunch-runtime/bunch-business) · 로그인, 초대, 사진, 발행 등 HTTP 결과. 푸시 등록과 실제 전송은 구분한다. |
| 사용자가 다시 활동하는가? | [BUNCH Product](https://grafana.bunch.kr/d/bunch-product/bunch-product) · 전환, 그룹 기여, 코호트 리텐션 |

기존 알림 계약은 Loki의 최근 1분 요청 종료 로그에서 5xx가 한 건 이상이거나 Prometheus의 앱 수집이 1분간 끊기면 Discord #error로 전달하는 것이다. 앱 수집 성공률만으로 외부 가용성을 판단하지 않는다.

### DB 모니터링과 알림 경로

```text
DB timer → 집계 파일 ← SSH 강제 명령 ← 앱 Docker 브리지 ← Prometheus
                                                         ↓
                                      BUNCH Overview와 Grafana 알림 → Discord #error
```

운영 DB의 `bunch-db-collect.timer`가 20초마다 호스트 통계, 읽기 전용 SQL과 Redis INFO, 백업 상태를 집계해 `/var/lib/bunch-db-metrics/metrics`를 원자적으로 교체한다. 운영 앱의 `~/bunch-deploy/db-monitor/bridge.py`는 Docker `bunch_default` 게이트웨이의 9817 포트에만 바인딩된다. Prometheus가 30초마다 이 브리지에 요청하면 브리지가 SSH로 집계 파일만 읽는다. DB 서버에는 9817 리스너가 없다.

- **접근 제한**  앱 전용 키는 `~/.ssh/bunch_metrics`다. DB의 authorized_keys에서 앱 VPC 원본 IP 한 곳, restrict, 고정 cat 명령을 모두 적용한다. DB 호스트 키는 별도 `bunch_metrics.known`에 고정한다. 호스트 변경 시 신뢰 경로로 재확인한다.
- **재기동**  앱 bunch 계정 cron이 매분 flock으로 브리지 단일 실행을 보장한다. 앱 재부팅 때 Docker가 준비된 다음 분에 다시 시도한다. 네트워크가 재생성되면 실제 게이트웨이와 Prometheus 볼륨의 `/prometheus/bunch-db.json`을 대조한다. 이 파일은 한 항목의 targets 배열에 게이트웨이와 포트를 넣는다.
- **진단 순서**  DB에서 타이머와 스냅샷 생성 시각, 앱에서 브리지와 SSH 강제 명령, Prometheus에서 `up{job="bunch-db"}`와 `changes(bunch_db_collected_seconds[3m])`, Grafana의 등록 규칙과 평가 결과, Discord 수신 메시지를 차례로 확인한다. 백업 성공은 DB 호스트의 파일 쌍과 체크섬 기준이다. Mac 사본 동기화와 복원 성공은 별도 확인한다.

**운영 검증 · 2026-12-26 KST**  기존 앱 규칙 2개와 DB 규칙 10개를 확인했다. 실제 백업 실패 신호에 55초 동안 테스트 값만 더한 임시 규칙으로 [00시 42분 발생](https://discord.com/channels/1555888046958973080/1563434608157003919/1586046495172337736)과 [00시 43분 복구](https://discord.com/channels/1555888046958973080/1563434608157003919/1586046771300405259)를 확인한 뒤 임시 규칙을 삭제했다. 운영 백업이나 DB는 중단하지 않았다.

| 경고 | 저장소의 발화 조건 | 지속 시간 |
|---|---|---|
| DB 수집 중단 | 대상 소실, 조회 실패 또는 스냅샷이 120초 이상 오래됨 | 1분 |
| PostgreSQL / Redis | DB 호스트 내부에서 SQL 또는 INFO 조회 실패 | 1분 |
| 백업 실패 | 서비스 실패, 최신 파일 쌍 또는 SHA-256 검증 실패 | 즉시 |
| 백업 예약 중단 / 지연 | 타이머 비활성 또는 마지막 정상 파일 생성 후 26시간 초과 | 1분 |
| DB 리소스 | 루트 디스크·DB 연결 각각 85% 초과, 메모리·CPU 각각 90% 초과 | 5분 |

DB 경고는 5분 간격으로 반복하고 복구 시에도 알린다. 수집 중단 시 개별 규칙은 직전 상태를 유지하므로 먼저 스냅샷 시각을 확인한다. DB 내부 접속 검사가 성공해도 앱에서 DB까지의 VPC 경로는 따로 확인한다.

수집 대상이 남아 있으면서 up이 0이면 리스너·방화벽·응답을 확인한다. 대상 자체가 사라졌다면 file_sd 파일과 마운트를 확인한다. up이 1이어도 DB·Redis 접속은 실패할 수 있다. 마지막 백업 성공 기록이 없는 경우도 별도로 확인한다.

### Grafana 파일이 있는데 알림이 오지 않을 때

운영 이력상 프로비저닝 파일은 있었지만 등록 규칙이 0개였고 관리자 reload로 복구했다. 다음 세 단계를 모두 확인한다.

1. **등록** — ~/monitoring/grafana/provisioning/alerting과 실제 마운트를 비교한다. 올바른 조직을 선택한다. 저장소 rules.json의 bunch 그룹은 앱 2개와 DB 10개로 총 12개다. GET /api/v1/provisioning/alert-rules로 예상 UID, 개수, 일시중지 상태를 확인한다. 0개이거나 누락됐으면 조직·권한·설정 오류를 먼저 확인한다.
2. **평가** — GET /api/prometheus/grafana/api/v1/rules 또는 Alerting 화면에서 각 그룹의 최근 평가 시각, health, state와 오류를 확인한다. 승인된 복구라면 기존 설정을 백업하고 POST /api/admin/provisioning/alerting/reload를 실행한다. 다음 평가 이후 등록과 평가를 모두 다시 확인한다.
3. **전달** — 정책 라벨, 음소거, 연락처를 확인한다. 승인된 합성 테스트로 동일 라우팅을 거쳐 #error에 도착한 시각과 규칙명을 대조한다. 복구 알림이 켜진 규칙은 resolved까지 확인한다. 연락처 테스트만 성공했다면 규칙 전달 확인은 미완료다. 운영 DB나 백업을 강제로 중지하지 않는다.

## 5. 백업과 복구

운영 DB의 bunch-pg-backup.timer가 매일 03시 KST에 pg_dump -Fc를 실행한다. 정지 중 놓친 예약은 Persistent 설정으로 다음 기동 때 보완한다. 실패 시 15분 간격으로 재시도하며 2시간에 시작 3회 제한이 있다.

| 점검 위치 | 확인할 내용 |
|---|---|
| DB 서버 | ~/db/backups/daily에 암호화 덤프와 SHA-256 검증 파일이 함께 있어야 한다. 30일 경과분도 최신 30개는 유지한다. |
| 운영자 Mac | 로그인 중 kr.bunch.pg-backup-sync가 매시간 누락분을 가져온다. ~/.local/share/bunch-pg-backup의 last-sync와 archives 최신 파일 시각을 따로 비교한다. Mac 사본은 자동 삭제되지 않는다. |
| 복구 훈련 | 기존 README.md와 verify.sh 절차에 따라 승인 후 Mac에서 복호화한 스트림을 DB 호스트의 네트워크 격리 임시 PostgreSQL에 복원한다. 테이블·행·무효 인덱스와 임시 컨테이너 정리를 확인한다. |

DB에서 다음 명령으로 예약과 실행 결과를 구분한다.

~~~sh
systemctl list-timers --all bunch-pg-backup.timer
systemctl show bunch-pg-backup.timer -p ActiveState -p UnitFileState
systemctl show bunch-pg-backup.service -p Result -p ExecMainExitTimestamp -p NRestarts
~~~

**확인 기록** 12월 26일 00시 25분 KST 서비스 성공과 Mac 사본 두 개의 SHA-256 일치를 확인했다. 점검 당시 타이머는 active였고 첫 예약은 03시로 LAST는 비어 있었다. 첫 정기 실행은 03시 이후 새 덤프와 동기화로 확인해야 한다. 기존 복원 훈련 기록은 두 번 모두 56개 테이블, 10,004행, 무효 인덱스 0개였다. 이번 조회에서는 복원을 다시 실행하지 않았다.

**복구 범위** 이 덤프로는 R2 사진, Redis, DB 역할·암호, WAL 기반 임의 시점 복구를 보장할 수 없다. Mac 장기 미접속 시 보관 기간을 넘긴 사본이 빠질 수 있다. 복호화 수단의 별도 암호화 보관 및 인계 가능 여부를 확인한다.

## 6. 다음 담당자가 남길 기록

장애 또는 변경마다 환경, KST 시각, 배포 SHA와 슬롯, 영향 구간, 조치, 정상화 근거, 미확인 사항을 남긴다. 알림 변경에는 등록 규칙 수와 누락 UID, 최근 평가 상태, Discord 수신 시각을 함께 남긴다. 인증 정보와 원문 로그는 붙이지 않는다.

- **배포 기준** — .github/workflows/ci.yml, .github/scripts/deploy_blue_green.sh, deploy/blue-green/README.md
- **관측 기준** — docs/operations/monitoring.md, deploy/monitoring, 운영 앱의 ~/bunch-deploy/monitoring과 ~/monitoring/grafana
- **백업 기준** — DB 서버의 systemd 유닛과 운영자 Mac의 ~/.local/share/bunch-pg-backup/README.md

## 7. DB 모니터링을 다른 호스트로 옮길 때

1. **DB 수집**  Python 3.11 이상에서 `deploy/monitoring/db`의 단위 테스트를 실행한다. 컨테이너 이름, 운영 DB 이름, 백업 경로를 대조한 후 DB 호스트에서 `sudo bash install.sh`로 수집기와 타이머를 설치한다. `/var/lib/bunch-db-metrics/metrics`에는 수치만 들어가야 한다.
2. **SSH 경계**  운영 앱의 bunch 계정에 전용 키 쌍을 새로 만든다. DB의 authorized_keys에 해당 공개키를 추가할 때 다음 형식을 사용한다. 기존 관리자 키는 변경하지 않는다. 앱의 `~/.ssh/bunch_metrics.host`에는 DB 사설 IP 한 줄을, `~/.ssh/bunch_metrics.known`에는 검증된 DB 호스트 공개키를 사설 IP와 함께 저장한다. 일반 SSH로도 호스트 키 검사를 끄지 않는다.

```text
restrict,from="<앱 VPC IP>",command="/usr/bin/cat /var/lib/bunch-db-metrics/metrics" <전용 공개키>
```

3. **브리지**  앱의 `~/bunch-deploy/db-monitor/bridge.py`를 설치하고 기존 crontab을 보존하며 아래 항목만 추가한다. 이 브리지는 앱의 Docker 브리지에서만 접근 가능하다. Docker 네트워크에 참여한 다른 컨테이너에서도 집계값을 읽을 수 있다.

```cron
* * * * * /usr/bin/flock -n /home/bunch/bunch-deploy/db-monitor/lock /usr/bin/python3 -I -B /home/bunch/bunch-deploy/db-monitor/bridge.py 2>/dev/null
```

4. **수집 확인**  Prometheus 볼륨의 대상 파일은 `[{"targets":["<Docker 게이트웨이>:9817"]}]` 형식이다. 파일 권한과 경로를 확인하고 promtool 검증 후 HUP으로 다시 읽힌다. 대시보드와 규칙을 적용하기 전 DB 지표가 두 주기 이상 갱신되는지 확인한다. 알림은 관리자 reload 후 등록과 평가를 따로 확인한다.
5. **이전 구성으로 복구**  12월 26일 작업 전 파일은 앱의 `~/bunch-deploy/backups/db-monitor-1226/old`에 있다. 후속 변경 유무부터 대조한다. Grafana는 파일에서 사라진 규칙을 유지할 수 있으므로 이번에 추가한 DB 규칙 UID만 deleteRules로 해제하고 기존 규칙·템플릿과 Overview를 복구한다. Prometheus 단일 마운트 파일은 기존 inode를 유지해 내용을 복원하고 검증 후 HUP을 보낸다. 브리지 cron 항목과 해당 브리지 프로세스, 전용 SSH 공개키만 정리하고 DB의 bunch-db-collect.timer를 중지한다. bunch-pg-backup.timer는 계속 실행한다.
