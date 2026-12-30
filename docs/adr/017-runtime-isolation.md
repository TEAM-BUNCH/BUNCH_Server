# 017. 개발·운영 환경과 운영 데이터 서버의 분리

accepted · dev 반영 2026-12-14 · 기록 2026-12-30

## 한 서버에서 공유하던 자원

기존 가비아 서버에서는 개발·운영 JVM이 동시에 뜨면서 메모리를 두고 경합했다.
개발 앱을 재기동하거나 부하를 가해도 운영 서비스에 미치는 영향을 줄이기 위해 개발 환경 전체를 홈서버로 옮겼다.
운영에서는 앱을 교체할 때 PostgreSQL과 Redis를 독립적으로 유지할 수 있도록 데이터 서버도 분리했다.

## 세 호스트와 두 배포 경로

```mermaid
flowchart TB
    DEV["개발 요청"] --> DT["개발 Cloudflare Tunnel"]
    PROD["운영 요청"] --> PT["운영 Cloudflare Tunnel"]
    CI["GitHub Actions"] -->|dev · Tailscale 경유 SSH| DA
    CI -->|main · Tailscale 경유 SSH| PA
    subgraph HOME["개발 홈서버"]
        DT --> DN["Nginx"] --> DA["개발 앱"]
        DA -->|내부 네트워크| DD["개발 PostgreSQL · Redis"]
    end
    subgraph APP["가비아 운영 앱 서버"]
        PT --> PN["Nginx"] --> PA["운영 앱"]
        M["Grafana · Prometheus · Loki · Alloy"]
    end
    subgraph DATA["가비아 운영 데이터 서버"]
        PG["PostgreSQL"]
        RD["Redis"]
    end
    PA -->|VPC · TLS| PG
    PA -->|VPC · 비밀번호 인증| RD
    DA --> DR["개발 R2 버킷"]
    PA --> PR["운영 R2 버킷"]
```

- **사용자 요청**은 환경별 Tunnel과 Nginx를 거쳐 활성 앱으로 들어간다. 개발 PostgreSQL과 Redis는 홈서버의
  Docker 네트워크 안에서만 사용한다. 사진도 환경별 R2 버킷과 접근 자격을 분리한다.
- **운영 데이터 연결**은 VPC 사설 주소에만 포트를 열도록 구성한다. PostgreSQL은 운영 앱의 출발지와 TLS를 요구한다.
  Redis는 비밀번호를 요구하며 가비아 VPC 구간에서 TLS를 쓰지 않으므로 바인딩과 방화벽을 함께 확인해야 한다.
- **자동 배포**는 GitHub Actions의 환경과 Tailscale 태그를 나눠 개발은 홈서버, 운영은 앱 서버에만 접속한다.
  배포 스크립트는 비활성 앱 슬롯을 준비하고 Nginx의 대상을 바꾼다.
  운영 DB 컨테이너는 교체하지 않지만 새 앱 기동 시 Flyway가 두 슬롯이 공유하는 스키마를 변경할 수 있다.

## 분리 후에도 남는 장애 범위

**동작 비교**로 보면 한 호스트에 모두 둘 때보다 관리할 서버가 늘고, 운영 앱이 정상이어도 VPC 연결이 끊기면
DB를 사용하는 요청이 실패한다. 이때 앱 슬롯만 바꿔도 두 버전이 같은 데이터 서버를 바라본다.
운영 앱 호스트 전체가 멈추면 두 슬롯과 같은 호스트의 관측·알림 서비스도 함께 멈출 수 있다.

2026-12-26 인수인계 기록에서 세 호스트의 역할과 배포 경로를 확인했다.
당시 Tailscale 접근 정책과 가비아 방화벽 전체는 재검증하지 않았다.
호스트 장애 중에도 서비스나 장애 알림을 유지해야 한다면 앱과 관측 서비스의 배치를 다시 검토한다.
AWS 이전은 향후 전환 계획으로 남아 있다.

## 근거

- [#314 서버 분리와 Tailscale 배포](https://github.com/TEAM-BUNCH/BUNCH_Server/pull/314) · [환경 계약](../operations/environments.md) · [운영 점검 기록](../infra-handoff.md) · [배포 및 이전 절차](../../deploy/README.md)
- [개발 Compose](../../deploy/dev/compose.yaml) · [운영 앱 Compose](../../deploy/compose.yaml) · [운영 데이터 Compose](../../deploy/db/compose.yaml) · [블루그린 구성](../../deploy/blue-green/compose.yaml)
- [CI 환경 선택](../../.github/workflows/ci.yml) · [배포 경로 테스트](../../.github/scripts/tests/test_deploy_image.py) · [데이터 서비스 없이 앱을 교체하는 테스트](../../deploy/blue-green/test_deploy.py)
