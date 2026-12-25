# 서버 모니터링·Discord 알림 Spec

## 목적과 범위

BUNCH 운영 앱 서버의 요청 로그·메트릭을 Grafana에서 조회하고,
첫 5xx와 앱·DB 수집 중단, DB 자원 부족과 백업 이상을 Discord로 알린다. 이 문서는 승인된 최소 구현 계약이며,
이전의 오류율·지연·힙 임계값 계획을 대체한다. 실제 운영 배포·웹훅 수신 완료를 뜻하지 않는다.
제품 API·DB 스키마·앱 내 알림·APNs 계약은 바꾸지 않는다.
구현은 [이슈 #13](https://github.com/Kusitms-34th-Bunch/BUNCH_Server/issues/13)에서 추적한다.

| 구성 | 책임·내부 연결 |
| --- | --- |
| Actuator·Micrometer Prometheus | 앱 `8081`에서 health·Prometheus 제공 |
| Alloy | Compose project `bunch`, service `app`·`app_green`의 Docker 로그 → Loki |
| Loki | 요청 로그 보관·최근 1분 5xx 집계, 내부 `3100` |
| Prometheus | `nginx:8081/actuator/prometheus` 수집, 내부 `9090` |
| Grafana | 메트릭·로그 대시보드, 앱·DB 알림 평가·Discord 전송, 내부 `3000` |

`deploy/compose.yaml`과 `deploy/monitoring/`이 실행 설정의 원본이다.
모니터링 이미지 버전은 고정 태그를 사용한다. 별도 Alertmanager·앱 Discord appender·
전송 서버·recording rule·배포 이력 시스템은 두지 않는다.
외부 HTTPS·앱 호스트 전체·Tunnel, 고가용성과 분산 추적은 범위 밖이다.

## 블루그린 수집

`deploy/monitoring/config.alloy`와 `prometheus.yaml`을 단일 원본으로 사용한다.
[블루그린 배포](blue-green-deployment.md)의 모니터링 overlay도 이 파일을 마운트하며,
기존 환경 파일·자격 증명·프로젝트 이름·데이터 볼륨은 유지한다.

- Prometheus는 Nginx 관리 포트에서 활성 슬롯만 수집한다. job `bunch`와 간격 15초를 유지한다.
- Alloy는 project `bunch`로 제한한 뒤 service `app|app_green`을 선택하고 5초마다 발견 대상을 갱신한다.
  두 슬롯의 요청 종료 로그는 함께 5xx 집계에 포함된다. 다른 프로젝트·데이터 서비스는 제외한다.
- Nginx 관리 포트는 내부 전용이다. 전환·rollback 후 수집과 양쪽 슬롯 로그는 도입 시 확인한다.
  설정 validator 통과만으로 실제 수집 성공을 주장하지 않는다.

## 앱 관측 계약

- 승인된 의존성은 `spring-boot-starter-actuator`, `micrometer-registry-prometheus`다.
- API `8080`과 관리 `8081`을 분리한다. 관리 HTTP 노출은 `/actuator/health`,
  `/actuator/prometheus`만 허용하고 health 상세는 숨긴다. 내부 수집에 제품 JWT를 요구하지 않는다.
  API 포트나 공개 Tunnel에서는 관리 정보를 제공하지 않는다.
- 관리 포트·Alloy·Loki·Prometheus의 호스트 포트를 열지 않는다. Grafana는 기존 Tunnel의
  별도 관리자 HTTPS hostname으로만 연결하며 익명 접근·회원 가입을 끄고 인증을 유지한다.
- Prometheus job은 `bunch`와 `bunch-db`, 로그·알림 식별 라벨은 `service=bunch`, `environment=prod`다.
  HTTP 메트릭의 URI는 매핑 템플릿을 사용한다. 원문 URL·query·토큰·회원 ID·요청 ID를 라벨로 쓰지 않는다.
  HTTP 처리 시간 히스토그램을 활성화하여 p95와 p99를 계산하고 대시보드에서 관리 요청을 제외한다. `up=1`은 메트릭 수집 성공이며 API·DB·Redis 정상 보장이 아니다.
- 기존 `traceId / eventId / userId` MDC·요청 시작/종료·MDC 정리·초대 토큰 마스킹을 유지한다.
  MDC 필터를 JWT 필터보다 먼저 실행하여 인증 필터에서 조기 반환한 503도 요청 종료 로그로 남긴다.
  응답의 `error.detail.eventId`로 같은 요청을 찾는다.
- Alloy는 날짜로 시작하는 로그와 후속 스택 행을 묶고 수집 위치를 볼륨에 보관한다.
  Loki 인덱스 라벨은 `service / environment`, ID·level은 structured metadata로 사용한다.
  요청/응답 본문·인증 헤더·쿠키·원문 토큰·사진 데이터를 추가 수집하지 않는다.
- **5xx 원본은 요청 종료 로그의 `status=5xx`다.** WARN으로 기록된 처리 오류도 포함하며,
  ERROR 레벨 로그 수나 Prometheus counter 증가량으로 대체하지 않는다. 따라서 첫 실패 요청도
  counter의 이전 scrape 유무와 무관하게 검출한다. 4xx·일반 WARN/ERROR 로그는 이 알림의 대상이 아니다.

## 알림 계약

평가는 **10초 간격**이다. Grafana의 파일 프로비저닝으로 규칙·contact point·notification policy를 관리한다.

| 규칙 | 조건 | `for` | 최초 대기 | 반복 | 복구 전송 |
| --- | --- | --- | --- | --- | --- |
| 첫 5xx | Loki 최근 1분 요청 종료 로그 중 5xx 합계 ≥ 1 | `0s` | `group_wait: 0s` | `5m` | 끔 |
| 앱 수집 중단 | Prometheus `up{job="bunch"}=0` 또는 대상 소실 | `1m` | `group_wait: 0s` | `5m` | 켬 |
| DB 수집 중단 | 대상 소실, scrape 실패 또는 120초 이상 지난 스냅샷 | 1분 | 0초 | 5분 | 켬 |
| PostgreSQL / Redis | DB 호스트 내부에서 각각 SQL / INFO 조회 실패 | 1분 | 0초 | 5분 | 켬 |
| 백업 실패 | 서비스 실패, 최신 파일 쌍 또는 SHA-256 검증 실패 | 즉시 | 0초 | 5분 | 켬 |
| 백업 예약 중단 / 지연 | 타이머 비활성 또는 마지막 정상 파일 생성 후 26시간 초과 | 1분 | 0초 | 5분 | 켬 |
| DB 자원 | 루트 디스크 85%, 메모리 90%, CPU 90%, 연결 85% 초과 각각 | 5분 | 0초 | 5분 | 켬 |

DB 서버는 SSH 강제 명령으로 앱 호스트에 집계 파일만 제공한다. [운영 인수인계](../infra-handoff.md)의 DB 모니터링 절차를 따른다. Prometheus는 30초마다
`bunch-db`를 수집한다. 대상은 운영 볼륨의 `/prometheus/bunch-db.json`에 한 건만 둔다.
DB 수집 자체가 끊기면 별도 중단 규칙이 동작하고 개별 규칙은 KeepLast로 기존 상태를 유지한다.
백업 정상은 DB 호스트의 암호화 파일과 체크섬 기준이다. Mac 복사, 실제 복원, R2와 Redis는 별도 검증한다.

규칙별로 묶으며 `service / environment / alertname`을 식별에 사용한다.
5xx는 Loki에 수집된 다음 평가에서 바로 firing한다. 정상 트래픽이나 최소 요청 수를 기다리지 않는다.
최근 1분 창에서 사라지면 정상 상태로 돌아가지만 Discord 복구 메시지는 보내지 않는다.
반복 5분은 같은 firing 그룹이 지속될 때의 간격이다. 정상으로 돌아간 뒤 새 5xx가 발생하면
새 firing 전환으로 다시 전송될 수 있으므로 전역 5분 rate limit을 뜻하지 않는다.
앱 수집 중단은 1분 유지 후 알리고 수집 재개 시 복구를 보낸다.

무트래픽은 장애가 아니다. 5xx 조회식은 빈 결과를 `vector(0)`으로 보완하고,
수집 중단은 대상 소실을 조회식에서 명시적으로 포함한다. 앱 수집 규칙의 실제 No Data/Error는
`KeepLast`로 기존 상태를 유지하여 조회 실패를 정상 복구로 보내지 않는다.
5xx 규칙의 No Data/Error는 각각 Grafana의 `NoData`/`Error` 상태로 다룬다.
이때 Grafana 기본 데이터 소스 알림이 발생할 수 있으므로 앱 규칙 두 개와 구분해 확인한다.
Loki/Grafana 자체 중단은 같은 호스트의 규칙으로 확실히 알릴 수 없으며, 관측 실패가 5xx가 없다는 증거도 아니다.

### 실제 탐지 지연

`for: 0s`는 요청 순간의 전송을 뜻하지 않는다. 요청 종료 → Docker 로그 → Alloy 읽기·
멀티라인 대기·배치 전송 → Loki 조회 가능 → 다음 Grafana 평가(정상 주기에서 최대 약 10초) →
Discord 전송 시간이 더해진다. `group_wait: 0s`는 추가 묶음 대기만 없앤다.
현재 명시하지 않은 Alloy 기본값은 multiline 대기 최대 3초와 write 배치 대기 최대 1초다.
짧은 정상 수집 지연에서 첫 5xx를 다음 평가에 잡는 것이 목표이며, 장애·부하·네트워크가 있으면
10초 내 수신을 보장하지 않는다. 수집이 1분 창보다 늦으면 놓칠 수 있다.

최초 기동은 이미지 pull·컨테이너 준비·Grafana 프로비저닝·Alloy 연결·첫 scrape와 평가까지 필요하다.
Grafana/Loki가 준비되기 전에는 즉시 탐지할 수 없다. Docker 대상 발견은 5초 간격으로 갱신하므로 앱 재생성 후 새 대상 연결에도 지연이 추가될 수 있다.
앱 수집 중단 탐지에는 다음 scrape까지의 시간,
다음 평가까지의 시간, `for: 1m`과 전송 시간이 더해진다. Prometheus 수집 간격은 15초다.
기동/규칙 재설정 시 pending 상태가 다시 시작될 수 있어 재기동 직후의 즉시 장애 알림도 보장하지 않는다.
이 지연 설명은 [Grafana 평가 주기·pending 정의](https://grafana.com/docs/grafana/latest/alerting/fundamentals/alert-rule-evaluation/)와
[Alloy multiline](https://grafana.com/docs/alloy/latest/reference/components/loki/loki.process/),
[write batch](https://grafana.com/docs/alloy/latest/reference/components/loki/loki.write/),
[Docker discovery](https://grafana.com/docs/alloy/latest/reference/components/discovery/discovery.docker/)의 기본값을 적용한 추정이며 실측 보장은 아니다.

### 전송·비밀값

- 운영 Compose는 `~/prod/.env`를 읽는다. Grafana 설정과 `DISCORD_WEBHOOK_URL`도 이 파일에 둔다.
- `GF_SERVER_ROOT_URL`은 실제 Grafana HTTPS URL이며 링크 생성에 사용한다.
  `GF_SECURITY_ADMIN_PASSWORD`는 초기 관리자 생성용이다. 기존 계정 비밀번호 변경은 별도 수행한다.
- 메시지는 규칙·서비스·환경·발생/복구·조건·Grafana 링크로 원인을 확인할 수 있게 한다.
  원문 로그·스택·사용자 정보·토큰·전체 멘션을 넣지 않는다.
- 개발·CI에서는 실제 운영 웹훅을 사용하지 않는다. 로컬 HTTP stub 검증과 운영 Discord 실제 수신은
  별도 증거다. Grafana 전송 오류가 앱 요청 처리에 영향을 주지 않는다.

## 대시보드·보관

운영 관측과 기획 지표를 네 개의 대시보드로 나눠 파일로 관리한다.

- **BUNCH Overview(`bunch`)**: Prometheus/Loki 기반으로 앱 수집 상태, 제품 API RPS·5xx,
  2xx 비율, HTTP 지연 p95·p99, JVM 힙·Hikari 풀과 요청 로그를 조회하고 traceId/eventId로 검색한다.
  무트래픽의 비율·지연은 계산 불가로 다루며 수집 실패를 정상 0으로 덮지 않는다.
  하단 상세 영역 11개는 기본으로 접혀 있다. 펼치면 수집 추이, CPU·디스크·JVM·GC·스레드,
  Hikari 연결 대기와 시간 초과, Redis 명령, 저장소 호출, 예약 작업, 인가 결과와 로그 건수를 조회한다.
  수집이 멈춰 표본이 없는 시간은 성공률 분모에서 빠진다. Hikari와 Lettuce는 앱에서 관측한다. DB 서버 영역의 카드·게이지와 자원 및 용량 추이는 DB 호스트에서 직접 측정한다.
  Loki 집계 패널은 두 슬롯의 운영 요청 종료 로그를 합산하며 로그 원문은 표시하지 않는다.
- **BUNCH API(`bunch-http`)**에서는 METHOD와 URI를 복수 선택할 수 있다.
  관리 경로를 제외한 요청의 처리량, 상태 코드, 4xx·5xx 비율, 지연 분포와 상위 10개 경로를 조회한다.
  상단 요약과 막대 순위는 선택 기간 전체를 집계한다. 추이 그래프는 각 시점 직전 30분을 기준으로 하며
  최대 지연은 앱이 내보낸 최근값이다. 오류 순위에는 해당 응답을 관측한 경로만 표시한다.
  요청 수는 카운터 증가량을 보간한 값으로 신규 시계열의 첫 요청은 빠질 수 있다.
  p95·p99는 히스토그램 추정치이므로 표본 수를 함께 확인한다.
  기능별 요청은 URI 패턴에 따라 중복 집계될 수 있어 사용자 수나 전환율로 해석하지 않는다.
- **BUNCH Business(`bunch-runtime`)**는 기존 주소를 유지한다. 소셜 로그인, 초대 참여, 사진 완료, 번들 발행,
  푸시 기기 등록은 HTTP 2xx, /ws 전환은 101 비율을 보여준다. 이미지 변환 시간, 재연결, 푸시 전송 결과는 알 수 없다.
  API의 기본 기간은 6시간, Business는 7일이며 두 화면 모두 5분마다 갱신한다. 표본이 없을 때는 빈 그래프나
  `—`가 표시될 수 있다. 이때 운영 대시보드의 수집 상태와 조회 기간을 먼저 확인한다.
- **BUNCH Product(`bunch-product`)**: PostgreSQL 읽기 전용 데이터소스(`uid: postgres`)를 통해
  DAU/WAU/MAU(사진 업로드·번들 코멘트/사진 추가·번들 생성/발행·피드 댓글 기준)와 Stickiness,
  번들 생성·발행 전환율 및 두 번째 번들 발행 번치 수·비율,
  소셜 로그인 유저 수, 가입·번치·초대 전환율, 초대한/초대 참여 번치 수, 최근 7일 활동 중인 번치 수,
  프로바이더·멤버 수 분포와 일별 추이를 조회한다(기본 30일, 5분 갱신, `maxOpenConns: 5`).
  읽기 전용 DB 계정(`grafana_reader`)에는 `default_transaction_read_only = on`과 `statement_timeout = '5s'`를 적용하며,
  앱 프로덕션 코드 변경은 두지 않는다.
  현재 DB에 저장하지 않는 일별 가입 미완료 이탈 추이와 초대 링크 열람 수는 범위 밖이다.
  Product의 그룹 기여는 사진 업로드와 번들 생성·발행으로 정의한다. 최근 7일간 기여자가 2명 이상인 번치 수와
  첫 기여 주의 번치 중 다음 주에도 기여가 있는 비율을 표시한다. 서울 시간 월요일 기준으로 다음 주가 끝난 코호트만 포함한다.

프로비저닝 파일과 고정 UID가 원본이며 UI 변경은 저장소에 반영해야 재현된다.

- Loki·Prometheus 보관은 7일이다. 실제 삭제에는 compaction 지연이 있고 디스크 압박 시
  수집·보관이 실패할 수 있으므로 최소 7일 보존 보장은 아니다.
- Docker 로그는 파일당 `10m`, 최대 `3`개로 회전한다. 바쁜 서비스의 로그가 수집 전에 회전하면 유실될 수 있다.
- Alloy 위치·Loki·Prometheus·Grafana 데이터는 영속 볼륨을 사용한다.
  기존 모니터링 볼륨을 보존하며 무손실·정확히 한 번 수집은 보장하지 않는다.
- Alloy의 Docker 소켓 `:ro`는 Docker API 권한을 읽기 전용으로 제한하지 않는다.
  이 접근 권한을 다른 모니터링 서비스에 추가하지 않는다.

## 배포·검증

[배포 안내](../../deploy/README.md)에 따라 운영 프로젝트와 네트워크를 공유하고 운영 앱만 수집한다.
실행 명령과 서버 마운트 적용은 [블루그린 안내](../../deploy/blue-green/README.md)를 따른다. CI는 설정을 검증한다.

자동 검증은 다음과 같다. 실제 실행 결과는 완료 보고에 남기며 이 목록 자체가 통과 증거는 아니다.

로컬 실행 명령은 [배포 안내의 검증 절차](../../deploy/README.md#로컬-검증)에 둔다.

- 설정 검사: 비밀값 출력 없는 기본 Compose `config --quiet`, 단일 Prometheus/Alloy 설정과 Loki 설정.
  overlay 병합은 별도 블루그린 검증에서 검사하며 Grafana 프로비저닝은 아래 smoke에서 확인한다.
- 로컬 HTTP stub: 실제 Grafana/Loki를 기동해 요청 종료 로그의 5xx 조회와 알림 프로비저닝·전송을 검증.
  stub는 운영 Discord를 호출하지 않는다. 이 smoke는 로그를 Loki에 직접 넣고 수집 대상을 치환하므로
  Alloy의 실제 Docker 로그 수집이나 Nginx 경유 전환은 검증하지 않는다. 실행 범위·대기 시간은 테스트 스크립트를 따른다.
- 앱 테스트: 관리 포트 분리·health/prometheus만 노출·인증 회귀·JWT 이전 503 요청 종료 로그·MDC 정리·마스킹.
- 별도 운영 확인: 첫 기동 후 메트릭·로그 조회, 지정 시험 채널의 발생/복구 수신·링크,
  재생성 후 데이터 유지·RAM/디스크 여유. 실제 운영 웹훅 전송은 별도 승인 범위다.

실패 시 이전에 검증한 모니터링 설정을 복원한 뒤 해당 서비스를 다시 기동한다.

## 참고

- [Spring Boot 관리 HTTP 포트](https://docs.spring.io/spring-boot/3.5/reference/actuator/monitoring.html)
- [Grafana 알림 파일 프로비저닝](https://grafana.com/docs/grafana/latest/alerting/set-up/provision-alerting-resources/file-provisioning/)
- [Grafana Discord contact point](https://grafana.com/docs/grafana/latest/alerting/configure-notifications/manage-contact-points/integrations/configure-discord/)
- [Grafana 알림 타이밍](https://grafana.com/docs/grafana/latest/alerting/configure-notifications/manage-notification-policies/)
