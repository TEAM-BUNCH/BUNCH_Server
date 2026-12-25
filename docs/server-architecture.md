# BUNCH 서버 아키텍처

2026년 12월 기준 · 사진을 함께 모으고 편집하는 서비스의 요청, 배포, 복구 흐름

번치는 모임 구성원들이 각자 찍은 사진을 한곳에 올리고, 여러 명이 하나의 기록을 동시에 편집하는 서비스다. 서버 설계에서 중요한 경계는 세 가지다. **사진 파일과 편집 데이터**, **개발과 운영의 실행 환경**, **배포 원복과 데이터 복구**를 각각 분리했다.

## 1. 요청은 어디로 가는가

```mermaid
flowchart TB
    Mobile["iOS · Expo / WKWebView"] --> Web["Vercel · Next.js BFF"]
    Mobile -->|WSS| Edge["Cloudflare"]
    Web -->|HTTPS| Edge
    Admin["관리자 웹 · Vite"] -->|HTTPS| Edge
    subgraph Prod["가비아 · 운영 앱 서버"]
        Tunnel["cloudflared"] --> Proxy["Nginx"]
        Proxy -->|활성 슬롯| App["Spring Boot · Kotlin"]
    end
    Edge -->|운영 Tunnel| Tunnel
    subgraph Data["가비아 · 운영 DB 서버"]
        PG[("PostgreSQL 16")]
        Redis[("Redis 7")]
    end
    App -->|VPC · TLS| PG
    App -->|VPC · 인증| Redis
    App --> R2["운영 R2 · 비공개 버킷"]
    App --> APNs["APNs · 푸시"]
    subgraph Dev["N100 홈서버 · 개발"]
        DT["cloudflared"] --> DN["Nginx"] --> DA["개발 앱"]
        DA --> Local[("개발 PostgreSQL · Redis")]
    end
    Edge -->|개발 Tunnel| DT
    DA --> DR2["개발 R2 · 비공개 버킷"]
```

| 실행 위치 | 배치한 구성 요소 | 선택한 이유와 남는 제약 |
| --- | --- | --- |
| 가비아 운영 앱 · 4 vCPU / 8 GB | Nginx, Spring Boot 블루그린 슬롯, 로그·지표 수집과 Grafana | 트래픽 전환과 관측을 한 호스트에서 운영한다. 호스트 전체가 중단되면 내부 알림도 멈출 수 있다. |
| 가비아 운영 DB · 2 vCPU / 4 GB | PostgreSQL, Redis, 백업 타이머, 호스트 수집기 | 앱 교체와 데이터 저장소의 생명주기를 분리한다. PostgreSQL과 Redis는 한 호스트의 장애를 공유한다. |
| N100 개발 홈서버 | 개발 앱과 자체 PostgreSQL·Redis | 개발 JVM이 운영 앱의 메모리를 점유하지 않는다. 개발 환경은 홈 네트워크와 전원 상태에 영향을 받는다. |

**세 가지 네트워크의 역할**을 구분하면 이 구조를 설명하기 쉽다. Cloudflare Tunnel은 사용자 요청을 서버로 전달한다. Tailscale은 GitHub Actions 실행기가 대상 서버에 SSH로 접속할 때 사용한다. 운영 앱의 PostgreSQL·Redis 연결은 가비아 VPC를 통과한다. PostgreSQL은 운영 앱의 사설 IP에서 오는 TLS 연결을 허용한다. Redis에는 인증을 적용했으며 점검 당시 TLS는 비활성 상태였다.

## 2. 사진 업로드와 공동 편집은 어떻게 이어지는가

```mermaid
sequenceDiagram
    participant C as 클라이언트
    participant A as Spring Boot
    participant S as R2
    participant D as PostgreSQL
    C->>A: 사진 업로드 권한 요청
    A->>D: 멤버십·한도·기존 사진 확인
    alt 같은 사진이 이미 있음
        A-->>C: 기존 사진 결과 반환
    else 새 사진
        A-->>C: 서명된 업로드 URL 발급
        C->>S: 사진 직접 PUT
        C->>A: 업로드 완료 요청
        A->>S: HEAD로 객체 확인
        A->>D: 처리 상태와 비동기 작업 기록
        A->>S: 이미지 검사 후 원본과 썸네일 저장
        A->>D: 사진과 업로더 정보 반영
    end
```

이 흐름은 서명 URL 방식의 예다. 사진 본문을 R2로 직접 보내면 최초 업로드 구간에서 앱 서버가 대용량 요청을 중계하는 부담이 줄어든다. 서버는 이후 이미지 검사와 변환을 담당한다. 파일 전송이 끝난 직후 앱이 닫히면 완료 요청이 누락될 수 있어, 별도 작업이 업로드 세션과 객체를 다시 대조한다. 서버가 파일을 직접 받는 방식도 지원한다.

사진을 모은 뒤에는 여러 멤버가 같은 번들 초안을 편집한다. 제목은 Automerge CRDT로 문자 변경을 병합한다. 사진과 장소는 항목 ID로 편집 대상을 식별한다. WebSocket과 STOMP는 변경 사항과 현재 편집 상태를 전달한다. 저장할 내용의 충돌 처리와 화면에 보이는 접속 상태를 구분한 설계다.

## 3. 배포 중 새 버전이 실패하면 어떻게 되는가

```mermaid
flowchart TD
    Change["dev 또는 main · 앱 빌드 대상 변경"] --> CI["GitHub Actions · 빌드와 테스트"]
    CI --> Registry["GHCR · 전체 커밋 SHA 태그"]
    Registry --> Select{"Tailscale 경유 SSH 배포"}
    Select -->|dev| Home["홈서버"]
    Select -->|main| App["운영 앱 서버"]
    Home --> Slot["비활성 슬롯에서 새 이미지 기동"]
    App --> Slot
    Slot --> Ready{"준비 상태 정상?"}
    Ready -->|실패| Stay["기존 슬롯 유지"]
    Ready -->|성공| Switch["Nginx 설정 검사와 경로 전환"]
    Switch --> Check{"35초간 프록시 검증 통과?"}
    Check -->|실패| Rollback["이전 프록시 설정 복원"]
    Check -->|성공| Stop["이전 컨테이너 중지 후 보존"]
```

두 환경 모두 같은 배포 절차를 쓰되 배포 대상을 분리한다. 각 실행은 전체 커밋 SHA 태그로 이미지를 지정해 공유 latest 태그가 다른 빌드로 바뀌어도 배포할 버전을 식별할 수 있다. 문서나 모니터링만 변경한 경우 앱 배포를 건너뛴다.

**왜 35초인가?** Nginx의 이전 워커 종료 제한은 30초다. 전환 직후 기존 앱을 종료하지 않고 그보다 길게 기다리면서 프록시 응답을 반복 확인한다. 이 시간은 가용성 보장 수치가 아니다. 장시간 유지된 WebSocket은 재연결이 필요할 수 있다. 같은 호스트의 블루그린 슬롯은 호스트 장애를 견디지 못한다.

**원복 전에 무엇을 확인하는가?** 이전 이미지를 다시 실행해도 Flyway가 적용한 DB 변경은 남는다. 이전 앱이 새 스키마를 읽고 쓸 수 있는지 확인해야 한다. 데이터 복구에는 별도의 백업과 복원 절차가 필요하다.

## 4. 백업 실패를 어떻게 알아채는가

```mermaid
flowchart TD
    API["앱 요청 로그"] --> Alloy --> Loki --> Grafana
    Actuator["앱 Actuator"] -->|15초| Prometheus
    subgraph DB["DB 호스트"]
        Host["CPU · 메모리 · 디스크"] --> Collect["20초마다 집계"]
        Probe["PostgreSQL SQL · Redis INFO"] --> Collect
        Timer["백업 실행 결과 · 예약 상태"] --> Collect
        Files["암호화 덤프 · SHA-256 검증"] --> Collect
        Collect --> Snapshot["집계 파일"]
    end
    Snapshot -->|전용 SSH 키로 읽기| Bridge["앱 Docker 브리지"]
    Bridge -->|30초| Prometheus
    Prometheus --> Grafana
    Product["PostgreSQL 읽기 전용 통계"] --> Grafana
    Grafana -->|앱 2개 · DB 10개 규칙| Discord["Discord 알림"]
```

화살표는 데이터가 전달되는 방향이다. 실제 조회는 Prometheus가 시작한다. 앱에서 DB의 수집 포트로 직접 요청했을 때 패킷이 DB 호스트에 도착하지 않았다. 기존 SSH 경로를 활용해 앱 호스트에서 집계 파일 하나만 읽도록 제한했다. 별도 포트를 공개할 필요가 없어졌고, 수집 장애를 진단할 때는 SSH 키와 브리지 상태도 확인해야 한다.

백업 서비스가 실패하면 첫 평가에서 경고한다. 예약이 중지되거나 최근 정상 파일이 26시간 넘게 갱신되지 않아도 알린다. 수집 자체가 끊기면 마지막 성공값을 정상으로 오인할 수 있어 수집 시각도 따로 감시한다.

## 5. 운영에서 확인한 결과와 한계

| 확인한 질문 | 검증 방법과 결과 | 이 결과로 알 수 없는 것 |
| --- | --- | --- |
| DB 상태가 실제로 보이는가? | Grafana의 DB 패널 16개에서 20개 쿼리를 실행하고 연속 갱신을 확인했다. | 외부 사용자 관점의 서비스 가용성 |
| 설정한 알림이 도착하는가? | 규칙 파일이 있지만 등록 규칙이 0개였던 상태를 발견했다. 다시 로드한 후 12개 규칙의 평가를 확인했고 합성 백업 실패 신호로 Discord 발생과 복구를 모두 검증했다. | 실장애 평균 복구 시간과 전체 장애 탐지율 |
| 암호화된 사본을 복원할 수 있는가? | Mac 사본을 격리된 PostgreSQL에 두 번 복원했다. 두 번 모두 56개 테이블, 10,004행, 무효 인덱스 0개를 확인했다. | R2 원본, Redis, 계정과 암호, 특정 시점까지의 변경분 복원 |

매일 03시 KST에 PostgreSQL 논리 백업을 생성한다. Mac은 로그인 중 한 시간마다 누락된 암호화 사본을 가져온다. 백업 파일의 무결성과 Mac 사본의 최신성은 다르다. 다음 개선 과제는 운영 앱 호스트 밖에서의 가용성 확인, 외부 사본의 지연 감지, 복호화 키의 별도 보관, R2 복구 검증이다.

## 면접에서 1분 안에 설명하기

> 번치는 여러 명이 사진을 올리고 하나의 기록을 함께 편집하는 서비스입니다. 개발과 운영 JVM이 같은 서버의 메모리를 쓰던 구조에서 개발 환경을 홈서버로 옮기고, 운영 앱과 DB는 가비아 사설망으로 연결했습니다. 사진은 서명 URL로 R2에 직접 올릴 수 있고, 서버가 완료 요청이 누락된 세션까지 다시 확인합니다. 배포할 때는 새 앱을 먼저 띄우고 Nginx를 전환한 뒤 35초간 응답을 검증합니다. 운영 중에는 알림 파일이 있어도 등록 규칙이 0개인 상태를 발견했습니다. 그래서 규칙이 실제로 평가되는지, Discord에 경고와 복구가 도착하는지, 암호화한 백업이 복원되는지 각각 검증했습니다. 여전히 앱 호스트와 모니터링이 같은 장애에 영향을 받기 때문에 외부에서 가용성을 확인하는 것이 다음 과제입니다.
