# 로컬 k6 부하 테스트

dev 코드의 조회 API 기준선을 만들고 병목 후보를 찾는다. 제품 코드·스키마를 바꾸지 않는다.
로컬 측정값은 운영 처리량이나 최대 동시 사용자 수를 보장하지 않는다.

## 준비

JDK 21, Docker Compose, Python 3.9 이상, [k6](https://grafana.com/docs/k6/latest/set-up/install-k6/)가 필요하다.
저장소 루트에서 실행한다. 기존 `.env`와 로컬/운영 DB는 읽지 않는다.

```bash
python3 loadtest/local.py start
python3 loadtest/local.py seed
python3 loadtest/measure.py --suite all --output baseline
```

`k6`가 PATH에 없으면 `K6_BIN=/절대/경로/k6`를 지정한다. 측정 중 빌드·통합 테스트나 다른 큰 작업을
함께 실행하지 않는다. 노트북은 전원에 연결하고 절전 상태로 전환되지 않게 한다.

| 서비스 | 전용 주소 |
| --- | --- |
| 앱 | `127.0.0.1:18089` |
| Actuator | `127.0.0.1:18090` |
| PostgreSQL | `127.0.0.1:55489` / DB·사용자 `bunch_loadtest` |
| Redis | `127.0.0.1:56389` |

Compose project는 `bunch-loadtest`다. 앱과 관리 포트도 loopback에 바인딩한다.
`local.py`는 Docker Unix socket만 허용하며 원격 Docker를 거절한다. 자식 프로세스에는
필요한 환경만 넘기고 운영 키·DB 설정은 상속하지 않는다.
JVM은 `-Xms256m -Xmx512m`, Hikari는 앱 기본값, 추천 조합과 스케줄러는 비활성화한다.
R2는 가짜 로컬 키로 URL 서명만 수행한다. 이미지 객체의 GET/PUT은 실행하지 않는다.

## 테스트 데이터와 인증

`seed.sql`은 DB·사용자 이름과 Flyway 이력을 제외한 모든 public 테이블이 비어 있는지
확인한 후 하나의 트랜잭션으로 데이터를 넣는다.
기존 데이터 삭제·TRUNCATE·자동 reset은 없다. 재실행하면 거절하고 기존 데이터를 유지한다.

| 데이터 | 규모 |
| --- | --- |
| 가입 완료·활성 회원 | 20명, 필수 약관 동의 포함 |
| 공개 번치·소속 | 4개, 번치당 5명·OWNER 1명 |
| 사진·이미지 자산·업로더 | 각각 1,000건, 번치당 사진 250건 |
| 최근 발행 번들 | 80개, 번치당 20개, 번들당 사진 10개 |
| 참여자·코멘트 | 각각 400건 |
| 승인 팔로우 | 4건, 순환 연결 |

모든 사진은 메타데이터만 존재한다. 피드의 팔로잉→공개 구간 전환과 사진함의 다음 커서를
실제로 실행할 수 있도록 구성한다. 미발행 초안·광고·좋아요·신고 등의 분포는 포함하지 않는다.

최신 dev에는 `auth/dev/token` API가 없다. `local.py`가 실행별 로컬 HS512 키와 회원별
JWT(`sub`, `role`, `sid`, `tokenType`, `jti`, 만료) 및 Redis `session:{sid}`를 함께 준비한다.
REST 요청은 실제 JWT 필터와 Redis 활성 세션 검사를 통과한다. 소셜 제공자 로그인·재발급은
이 측정의 범위가 아니다. 토큰·세션 TTL은 24시간이다. 만료되면 다음 명령으로 갱신한다.

```bash
python3 loadtest/local.py fixtures
```

토큰·로컬 서명 키·생성 fixture·원시 결과·앱 로그는 `.runtime/`에만 저장한다.
디렉터리는 0700, 파일은 0600으로 생성하며 Git에서 제외한다. 응답 본문이나 서명 URL을
공유 결과 문서에 복사하지 않는다.

## 실행 계획과 판정

| 순서 | 스크립트 | 조건 | 목적 |
| --- | --- | --- | --- |
| 1 | `smoke.js` | 1 VU, 30초 | 인증·회원/번치 일치·실제 데이터·다음 페이지 확인 |
| 2 | `api-baseline.js` | 피드 5 RPS, 30초 | JVM·쿼리 워밍업, 측정표와 분리 |
| 3 | `api-baseline.js` | API별 5→10→20 RPS, 각 120초 | API별 기준선 |
| 4 | `user-flow.js` | 5→10→20 흐름/초, 각 120초 | 목록→홈→사진 2페이지→피드 2페이지 |
| 5 | `mixed-read.js` | 40→80 RPS, 각 60초 | 기본 측정 통과 후 별도 탐색 |

API별 대상은 `bunches`, `home`, `photos`, `feed`다. 모든 단계는 별도 실행해 percentile을
섞지 않는다. baseline과 mixed-read는 한 반복이 한 요청이고, user-flow는 한 반복이 여섯 요청이다.
예를 들어 20 flows/s는 목표 약 120 HTTP requests/s다. VU 수를 실제 동시 접속자 수로 해석하지 않는다.

- 임시 통과 기준: HTTP 실패율 <1%, p95 <500ms, 응답 검증 100%, 누락 반복 0.
- 자동 중단: 15초 유예 후 HTTP 실패율 >5% 또는 p95 >1초.
- `success=true`뿐 아니라 비어 있지 않은 목록, 소속·홈·커서 계약을 확인한다.
- 누락 반복은 부하 생성기가 목표를 만들지 못했다는 뜻이다. 서버 성능 합격으로 처리하지 않는다.
- 스크립트는 외부 URL과 redirect를 거절한다. 실제 운영 URL로 재사용하는 도구가 아니다.
- 어느 단계든 실패하면 runner는 후속 단계를 중지하고 k6의 실패 코드를 보존한다.
- 관측 누락·수집 오류도 통과로 처리하지 않는다. `k6_exit_code`와 관측 실패를 구분해 보존한다.
- SIGINT/SIGTERM 중단 시 실행한 k6 프로세스 그룹을 정리하고 terminal `interrupted` 상태를 남긴다.

기본 측정은 약 31분이다. 실행 결과 디렉터리는 덮어쓰지 않는다. 별도 검증은 다른 이름을 쓴다.

```bash
python3 loadtest/measure.py --suite smoke --output smoke-check
python3 loadtest/measure.py --suite baseline --rates 5,10,20 --duration 120s --output api-check
python3 loadtest/measure.py --suite flow --output flow-check
# 위 측정이 모두 통과했을 때 추가 실행
python3 loadtest/measure.py --suite explore --output explore-check
```

`all`은 smoke·워밍업·API별 기준선·사용자 흐름까지 실행한다. 높은 부하 탐색은 별도 선택이다.
실패를 재측정할 때는 실패 결과를 남긴 채 다른 output 이름을 사용한다.

## 관측과 결과 해석

runner는 5초 간격으로 Actuator의 HTTP·JVM·CPU·Hikari 지표와 PostgreSQL·Redis의 Docker stats를
수집한다. PostgreSQL `pg_stat_database`도 단계 전후에 저장한다. 수집 실패도 별도 기록한다.
Actuator의 histogram p95는 버킷 근사값이고, 결과표의 p95/p99는 k6 클라이언트 측 지연이다.
기본 관측만으로 SQL별 병목을 확정하지 않는다. 필요하면 별도 `EXPLAIN (ANALYZE, BUFFERS)`를 수행한다.

각 결과 문서에는 기반 커밋, 장비·Docker 자원·JDK·k6·JVM 설정, 시드 규모, 실제 명령,
요청 수·실패율·p95/p99·누락 반복·종료 코드와 한계를 남긴다. 집계값만 `results/`에 커밋한다.
raw summary와 관측 파일은 `.runtime/`에 보존한다. 이미지 전송, 소셜 로그인, STOMP 공동 편집,
쓰기 정합성, Cloudflare/인터넷 왕복, 장시간 누수·운영 부하는 별도 범위다.

## 검증과 종료

```bash
K6_BIN=/절대/경로/k6 python3 -m unittest discover -s loadtest -p 'test_*.py'
docker compose -f loadtest/compose.yaml config --quiet
# 통합 테스트는 부하 측정과 다른 시간에 전용 DB로 실행
docker compose -f loadtest/compose.yaml exec -T postgres createdb -U bunch_loadtest bunch_test
JAVA_HOME=$(/usr/libexec/java_home -v 21) \
DB_URL=jdbc:postgresql://127.0.0.1:55489/bunch_test \
DB_USERNAME=bunch_loadtest DB_PASSWORD=bunch_loadtest_local \
REDIS_HOST=127.0.0.1 REDIS_PORT=56389 ./gradlew clean build
# 통합 테스트가 Redis를 변경할 수 있으므로 다음 측정 전에 fixtures를 갱신한다.
python3 loadtest/local.py fixtures
python3 loadtest/local.py stop
```

k6 검증은 실제 바이너리와 로컬 fixture가 필요하며, 준비되지 않으면 해당 검증은 skipped다.
`bunch_test` 생성은 최초 한 번만 필요하다. 종료 명령은 이번 앱 PID의 소유 표식을 확인하고
해당 앱과 Compose 서비스만 중지한다. 테스트 데이터와 원시 증거는 삭제하지 않는다.

## 참고

- [2026-12-03 로컬 측정 결과](results/2026-12-03-local-baseline.md) · [집계 CSV](results/2026-12-03-local-baseline.csv)
- [BOTEM loadtest](https://github.com/KUSITMS-BOTEM/BOTEM-BE/tree/develop/loadtest)
- [k6 arrival rate](https://grafana.com/docs/k6/latest/using-k6/scenarios/executors/constant-arrival-rate/)
- [k6 thresholds](https://grafana.com/docs/k6/latest/using-k6/thresholds/)
- [사진함 목록 계약](../docs/specs/photo/list.md), [피드 API 계약](../docs/specs/feed/api.md)
- [인증 계약](../docs/specs/auth/login.md), [번치 홈 계약](../docs/specs/bunch/home.md)
