# 블루그린 배포 실행

동작·실패 처리·제약은 [배포 계약](../../docs/operations/deployment.md)을 따른다.
기존 서버의 Compose와 `.env`를 사용한다. 아래 예시는 운영 `~/prod` 기준이며 개발은 `~/dev`에서 같은 절차를 수행한다.

## 최초 도입

1. Docker Compose v2 이상과 Python 3, 기존 앱의 curl·관리 health·API 응답을 확인한다.
   두 JVM을 함께 실행할 메모리와 DB pool 여유, 이전 앱과 호환되는 Flyway 변경을 확인한다.
   서버 Compose의 `app`에 고정 container_name·IP·호스트 ports가 있으면 슬롯 충돌을 먼저 해소한다.
2. 같은 커밋의 배포 파일을 다음 구조로 서버의 고정 경로에 복사한다.
   기존 서버 Compose·`.env`는 덮어쓰지 않는다.

   ```text
   ~/bunch-deploy/
   ├── blue-green/{deploy.py,compose.yaml,monitoring.compose.yaml,nginx/nginx.conf}
   └── monitoring/{config.alloy,prometheus.yaml}
   ```

3. 기존 앱 앞에 Nginx를 기동한다.

   ```bash
   cd ~/prod
   python3 ~/bunch-deploy/blue-green/deploy.py init
   ```

   실패하면 기존 앱·Tunnel을 유지하고 Nginx 상태를 확인한다. active.conf가 있으면 init을 반복하지 않는다.
4. Cloudflare에서 해당 환경 API와 같은 앱을 가리키는 모든 별칭의 Service를 `http://nginx:8080`으로 변경한다.
   공개 응답의 `X-Bunch-Proxy: blue-green`, 실제 API·업로드·WebSocket 재연결을 확인한다.
   DNS·hostname·Grafana 대상·Tunnel token은 유지하고 `8081`은 공개하지 않는다.
   모든 경로를 확인한 뒤에만 다음 파일을 만든다. 경로를 app으로 되돌리면 이 파일도 제거한다.

   ```bash
   touch .blue-green/tunnel-ready
   ```

5. 운영 모니터링이 있을 때만 수집 설정을 적용한다.

   ```bash
   export BLUE_GREEN_BASE="$PWD/compose.yaml"
   export BLUE_GREEN_ASSETS="$HOME/bunch-deploy/blue-green"
   export BLUE_GREEN_STATE="$PWD/.blue-green"
   docker compose -f "$BLUE_GREEN_BASE" -f "$BLUE_GREEN_ASSETS/compose.yaml" \
     -f "$BLUE_GREEN_ASSETS/monitoring.compose.yaml" up -d --no-deps prometheus alloy
   ```

   활성 슬롯 메트릭과 양쪽 슬롯 로그를 확인한다. 개발에 모니터링 서비스가 없으면 생략한다.

## 배포와 복구

최초 도입 후 앱 이미지 빌드 입력이 바뀐 dev/main push는 각각 `~/dev`·`~/prod`에 실제 배포한다.
CI는 latest·전체 SHA 태그를 게시하고 해당 실행의 커밋 SHA 이미지로 전환한다.
배포 코드·테스트만 바뀌면 검증만 수행한다. 수동 배포는 GHCR 읽기 인증이 유효한 세션에서 실행하며 기본 이미지는 latest다.

```bash
cd ~/prod
python3 ~/bunch-deploy/blue-green/deploy.py deploy
python3 ~/bunch-deploy/blue-green/deploy.py rollback
```

특정 릴리스 배포·복구는 GHCR 읽기 인증 후 전체 40자리 커밋 SHA를 지정한다.

```bash
python3 ~/bunch-deploy/blue-green/deploy.py deploy --sha <40자리-커밋-SHA>
python3 ~/bunch-deploy/blue-green/deploy.py rollback --sha <40자리-커밋-SHA>
```

SHA 지정은 실제 게시된 태그에만 가능하며, 도입 전 원래 blue는 보존 컨테이너 rollback을 사용한다.

인자 없는 rollback은 남겨 둔 직전 컨테이너를 사용하므로 다음 배포가 해당 슬롯을 교체하기 전까지만 가능하다.
복구 후 공개 API와 모니터링을 확인한다. 이미지 복구는 Flyway를 되돌리지 않는다.

전체 `docker compose up -d`나 활성 슬롯의 단독 재생성은 사용하지 않는다.
`.blue-green/`과 실행 중인 Nginx·모니터링이 마운트한 배포 디렉터리는 삭제·덮어쓰기하지 않는다.
정적 Nginx·모니터링 설정 변경은 별도 적용해야 한다.

## 로컬 검증

운영 환경 파일·웹훅을 사용하지 않는다. 앱 전환 검증은 격리된 HTTP stub을 사용한다.

```bash
python3 -m unittest discover -s deploy/blue-green -p test_deploy.py -v
python3 deploy/blue-green/smoke_test.py
```
