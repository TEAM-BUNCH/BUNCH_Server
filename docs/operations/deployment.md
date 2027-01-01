# 블루그린 앱 배포 계약

관련 이슈: #254, #270. 실행 명령은 [배포 안내](../../deploy/blue-green/README.md)를 따른다.

## 실행 경계

- 기존 `app`과 이를 상속한 `app_green` 중 한 슬롯만 새 요청을 받는다.
  경로는 `Cloudflare Tunnel → nginx:8080 → 활성 앱:8080`이다. 개발·운영은 각 Compose 프로젝트의 별도 Nginx를 사용한다.
- 기존 서버 Compose·`.env`·프로젝트 이름·DB·Redis·볼륨·사전·도메인을 유지한다.
  이미지 선택은 실행 명령에만 적용하며 환경 파일에 기록하지 않는다.
- 기본 이미지는 `ghcr.io/team-bunch/bunch_server:latest`다.
  dev/main CI는 검증한 이미지를 latest와 전체 커밋 SHA 태그로 함께 게시한다.
  CI는 해당 실행의 GITHUB_SHA 이미지로 고정해 브랜치 간 latest 갱신 경합을 피한다. 수동 deploy는 기본 latest를 사용한다.
- Docker HEALTHCHECK는 내부 관리 health를 15초마다 검사한다. 시작 유예 60초, timeout 5초,
  연속 실패 기준 3회를 유지한다. 새 배포 후보는 Docker healthy가 필수다.
- 원래 blue에 HEALTHCHECK가 없는 경우 init·현재 활성 검사·보존 컨테이너 rollback에서만
  실행 상태와 관리 HTTP health·API 응답으로 확인하며 기동을 기다린다. green에는 이 예외를 적용하지 않는다.

## CI와 최초 도입

- 앱 이미지 빌드 입력이 바뀐 dev/main push는 `build` 잡에서 검증 후 이미지를 게시하고,
  별도 `deploy` 잡이 브랜치에 맞는 GitHub Environment(`dev` / `prod`)에서 실행되어 각각
  개발 `~/dev`(홈서버)·운영 `~/prod`(운영 앱 서버)를 전환한다.
  공통 CI·기본 Compose·환경 예제 변경도 이미지 빌드 대상으로 보며, 분리된 서버 템플릿
  (`deploy/compose.yaml`, `deploy/db/`, `deploy/dev/`)은 CI에서 `deploy/validate_compose.sh`로 검증한다.
  배포 코드·테스트만 바뀌면 검증만 수행하며 다음 앱 릴리스에서 실행 파일을 전송한다.
  문서만 바뀌면 게시·배포하지 않는다. 로컬 HTTP stub 검증과 별도로 두 브랜치 모두 해당 서버 앱을 실제 전환한다.
- `deploy` 잡은 `tailscale/github-action@v4`로 환경별 ACL 태그(`tag:bunch-ci-dev` / `tag:bunch-ci-prod`)의
  ephemeral 노드에 접속한 뒤 전용 `ed25519` SSH 키와 고정된 `known_hosts`
  (`StrictHostKeyChecking=yes`, 비밀번호 인증·`accept-new` 미사용)로 대상 서버에 접속한다.
- CI는 게시한 커밋의 아래 6개 파일만 archive로 전송해 커밋별 releases 경로에서 실행한다.
  임시 GHCR 인증은 전송 후 pull·전환이 끝날 때까지 유지하고 종료 시 삭제하며,
  임시 SSH 키·`known_hosts`도 전송 종료 시 삭제한다.

  ```text
  deploy/blue-green/deploy.py
  deploy/blue-green/compose.yaml
  deploy/blue-green/monitoring.compose.yaml
  deploy/blue-green/nginx/nginx.conf
  deploy/monitoring/config.alloy
  deploy/monitoring/prometheus.yaml
  ```

- 대상 환경의 기존 Compose·`.env`·`.blue-green/active.conf`·`.blue-green/tunnel-ready`가 없으면
  인증·앱 배포 전에 실패한다. CI는 init·Cloudflare 변경·데이터 서비스 재생성을 하지 않는다.
- init은 정상 응답하는 기존 앱 앞에 Nginx만 기동한다. 공개 API와 모든 별칭이 Nginx를 경유해
  `X-Bunch-Proxy: blue-green`을 반환하는지 해당 환경에서 확인한 뒤 tunnel-ready를 만든다.
  init은 이 파일을 만들지 않는다. 공개 경로를 app으로 되돌리면 확인 파일도 제거한다.
- Nginx·모니터링 정적 설정과 마운트 변경은 별도 운영 적용이다. 실행 중인 마운트 경로는 보존한다.

## 전환과 복구

- 환경별 파일 잠금으로 배포를 직렬화한다. 일반 deploy는 활성 슬롯이 정상인지 먼저 확인한다.
- 자동 배포는 비활성 슬롯만 pull하고 `up -d --wait --wait-timeout 180 --no-deps`로 준비한다.
  후보 health와 API 루트 응답을 확인한 뒤 활성 설정을 원자 교체하고 nginx -t·reload한다.
  루트의 200·401·403·404 응답은 기동 확인이며 업무 기능 성공까지 증명하지 않는다.
- 관리 프록시는 Docker 이름 app_green의 밑줄로 인한 Tomcat Host 거부를 피하도록 Host를 localhost로 지정한다.
  이 설정은 내부 8081에만 적용하며 공개 API의 Host 전달은 유지한다.
- 프록시 내부 health와 정확한 슬롯 식별값으로 전환을 확인한다. 35초 drain 동안 검사한 뒤
  이전 앱만 정지한다. Nginx worker 종료 상한은 30초, Docker stop 유예는 45초다.
- 후보 준비 실패는 후보만 정지하고 기존 슬롯을 유지한다. 전환·drain 실패는 가능한 경우 이전 설정을
  복원하고 실패를 반환한다. 복구 확인도 실패하면 두 슬롯과 상태를 남기고 수동 확인한다.
- 인자 없는 rollback은 직전 컨테이너를 pull·재생성 없이 시작한다. 다음 배포가 준비 슬롯을 교체하기 전까지만 가능하다.
  `deploy --sha <전체 40자리 SHA>`와 `rollback --sha <전체 40자리 SHA>`는 게시된 해당 이미지를
  비활성 슬롯에 pull·기동한 뒤 같은 전환 절차를 사용한다.
  rollback은 장애 난 현재 슬롯의 정상 상태를 요구하지 않는다.
- rollback에서 복구 슬롯 전환을 확인한 뒤 장애·중단이 발생하면 확인되지 않은 장애 슬롯으로 되돌리지 않는다.
  두 컨테이너를 보존하고 실패를 보고한다. SIGKILL·전원 장애 이후에는 상태와 실제 경로를 수동 확인한다.
- DB·Redis 정지·재생성, 볼륨 삭제·복원, Flyway downgrade는 수행하지 않는다.

### V83 노크

[#367 노크](../specs/bundle/knocks.md)는 단일 이미지로 배포하되 활성화는 분리한다.
환경별로 자동 배포와 수동 전환이 겹치지 않게 하고 [슬롯 전환 명령](../../deploy/blue-green/README.md)을 따른다.
`BUNCH_COMMENT_KNOCK_ENABLED=false`가 기본값이다. OFF는 노크 GET·POST만 404로 막는다.
기존 알림 조회·open·대기 작업 처리는 유지한다. 구버전 JVM은 새 enum 행을 읽지 못할 수 있다.

1. **사전 검사** — 대상 SHA와 Flyway 이력을 대조한다. FCM V81·V82의 적용 순서와 누락 버전을 확인한다.
   V83을 먼저 적용하면 이후 낮은 번호가 자동 적용된다고 가정할 수 없다. 순서가 해결되지 않으면 보류한다.
   격리 DB에서 기존 데이터 업그레이드와 빈 DB 적용, 구버전의 기존 타입 읽기·쓰기,
   ON에서 만든 `COMMENT_KNOCK` Inbox·PushJob을 OFF에서 읽고 처리하는 회귀 검사를 통과해야 한다.
2. **두 슬롯 모두 OFF** — 환경 파일에 false를 명시한다. 첫 배포 후 같은 전체 SHA로
   `deploy --sha <SHA>`를 한 번 더 실행해 반대 슬롯도 교체한다. 매번 health·프록시 전환·drain과
   이전 슬롯 정지를 확인한다. 두 컨테이너의 이미지와 실제 플래그만 확인하고 환경 전체를 출력하지 않는다.
   인증한 초안 참여자로 두 경로가 각각 404인지, 기존 Inbox·자동 독촉이 정상인지 확인한다.
3. **활성화 조건** — 양쪽 슬롯과 별도 실행 중인 모든 알림 소비자가 V83 타입을 지원해야 한다.
   호환 OFF 컨테이너와 복구용 SHA를 기록한다. 지원 앱에서 알림 목록 디코딩과 카드·푸시 open,
   참여 제외 후 보기 전용·발행 모달·삭제 차단을 확인한다. 하나라도 미확인이면 OFF를 유지한다.
4. **활성화** — 환경 파일을 true로 바꾸고 같은 SHA로 비활성 슬롯을 재생성해 전환한다.
   기존 활성 슬롯은 OFF 복구용으로 보존한다. 인증 GET, 기존 알림 조회, Worker 오류와 대기열을 확인한다.
   전환 실패 시에도 후보가 이미 기록했을 수 있으므로 이 단계부터 호환 버전으로만 복귀한다.
5. **복귀** — 환경 파일을 false로 되돌린다. 실행 중인 컨테이너에는 파일 변경만으로 적용되지 않는다.
   직전 컨테이너가 호환 OFF임을 확인한 경우에만 인자 없는 `rollback`을 쓴다.
   교체됐거나 ON이면 `rollback --sha <검증한 호환 SHA>`로 OFF 컨테이너를 재생성한다.
   전환 후 두 경로의 404, 기존 노크 조회·open, 작업 처리와 요청 기록 보존을 확인한다.
   후속 배포도 호환 SHA 하한을 지킨다. 구버전 강제 복귀, CHECK 축소, 알림·작업·요청 기록 삭제는 금지한다.

### V71 슬롯과 광고 숨김 호환

후보 앱은 `spring.flyway.group=true`로 대기 중인 마이그레이션 전체를 한 트랜잭션에서 실행한다.
V71에서는 V72~V79가 함께 커밋되어야 한다. V73만 보이면 구버전 INSERT가 실패한다.
V78까지 적용된 DB에는 V79만 추가한다. 성공 후 앱을 복구해도 V79와 [숨김 호환 처리](../specs/feed/ads.md)는 유지한다.
마이그레이션 도중 실패하면 적용 전 상태로 돌아간다. 커밋 뒤 앱 기동 실패는 DB를 되돌리지 않는다.

이 설정은 이후 기동에도 적용된다. DDL 잠금은 커밋까지 유지되므로 장기 트랜잭션과 요청 대기 시간을 확인한다.
`CREATE INDEX CONCURRENTLY` 등 트랜잭션 밖에서 실행해야 하는 SQL은 같은 그룹에 넣지 않는다.
호환 구간을 나눠 적용하거나 `mixed`를 켜지 말고, 별도 실행 계획과 빈 DB부터의 검증을 먼저 마련한다.

## 한계와 검증 기준

두 JVM의 자원·DB pool 여유와 구·신 버전의 스키마 호환성이 필요하다.
앱 기동 중 워커도 실행될 수 있으므로 DB lease 경합·재시도·외부 부작용을 확인한다.
30초보다 긴 요청과 WebSocket은 종료될 수 있다. STOMP·presence는 메모리 상태이므로
재연결 후 snapshot을 다시 읽어야 하며 전환 중 양 슬롯 간 실시간 동기화는 보장하지 않는다.
서버·DB 장애, Nginx 자체 교체, 장기 다중 슬롯 분산은 이 배포의 보장 범위 밖이다.

자동 검증은 후보 실패·왕복 전환·보존 컨테이너 및 SHA 복구·연속 HTTP·진행 중 요청과
CI 전송 파일·인증 생명주기·실패 전파·실행 조건을 확인한다.
실제 공개 경로·업로드·WebSocket 재연결·양 슬롯 로그 수집은 별도 도입 확인이다.
