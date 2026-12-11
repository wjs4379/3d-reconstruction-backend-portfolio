# 부동산 도메인과 3D 작업 아키텍처

공개 코드의 책임과 경계를 설명한다. AI/프론트 소스·가중치·사용자 사진·운영 환경값은 포함하지 않는다. 실제 실행과 한계는 [검증 기록](validation.md)을 본다.

## 도메인을 분리한 이유

| 모델 | 책임 | 구분한 이유 |
|---|---|---|
| Property | 건물 | 한 건물의 여러 호실을 묶음 |
| Unit | 소유·관리하는 호실, 면적·입주 정보·위치 공개 범위 | 소유권과 원본 공간의 기준 |
| Room / API의 space | 거실·침실 등 호실 안의 공간 | 공간별 사진과 3D 작업을 독립 관리 |
| Room3DModel | 특정 공간의 분석·보정·재구성 작업 | 최신 작업에 덮어쓰지 않고 modelId로 결과 고정 |
| AiResultRecovery | 모델·단계별 AI 결과 조회 진행 기록 | 명령 전달과 결과 회수의 성공·실패를 별도 관리 |
| MediaAsset / UploadSession | 업로드 접수와 검증된 사진/모델 | 업로드 중인 파일과 공개 가능한 불변 자산 구분 |
| Listing | 매매·전세·월세 조건, 게시 상태, 선택한 사진/완료 모델 | 원본 공간과 광고 게시의 생명주기 분리 |
| VerifiedLocation | 서버가 확인한 주소·좌표 | 클라이언트 임의 좌표를 신뢰하지 않음 |

```mermaid
erDiagram
    PROPERTY ||--o{ UNIT : contains
    UNIT ||--o{ ROOM : contains
    ROOM ||--o{ ROOM_3D_MODEL : has_jobs
    ROOM_3D_MODEL ||--o{ AI_RESULT_RECOVERY : tracks_phases
    UNIT ||--o{ LISTING : has_offers
    UNIT ||--o{ MEDIA_ASSET : owns
    ROOM_3D_MODEL ||--o| MEDIA_ASSET : completed_model
    UNIT ||--o{ UPLOAD_SESSION : accepts
    VERIFIED_LOCATION o|--o{ UNIT : locates
```

이 그림은 책임 관계를 요약한다. 사진 자산은 sourceModelId가 없을 수 있고, 공간별 모델 선택은 Listing의 선택 데이터로 보관한다. 실제 제약은 [엔티티](../src/main/kotlin/com/portfolio/backend/domain/)와 [Flyway SQL](../src/main/resources/db/migration/)을 기준으로 한다.

## 요청과 저장 흐름

```mermaid
flowchart LR
    FE[프론트: 사진 보정·수동 가구 배치·GLB 생성]
    subgraph BE[Spring Boot Backend]
        API[JWT·소유권·V2 API]
        MEDIA[업로드 세션·내용 검증]
        WORKER[Outbox Worker: 명령 전달]
        RECOVERY[AI Result Recovery Worker: 결과 회수]
        CALLBACK[내부 원본 GET·phase callback]
    end
    DB[(MySQL: 도메인·모델·Outbox·결과 회수)]
    STORAGE[(local volume 또는 private S3)]
    AI[별도 AI: 방 분석·재구성]
    FE --> API
    API --> DB
    API --> MEDIA
    MEDIA --> STORAGE
    WORKER -->|lease·lock token| DB
    WORKER -->|불변 payload·멱등성 키| AI
    RECOVERY -->|단계별 task·lease·조건부 반영| DB
    RECOVERY -->|동일 aiRoomId 결과 GET| AI
    AI -->|사진 읽기·결과 통지| CALLBACK
    CALLBACK --> DB
    CALLBACK --> STORAGE
    FE -->|상태 조회·최종 GLB 업로드| API
```

AI는 사진별 보정점과 최종 점·선·viewerUp을 반환한다. AI 최종 SUCCESS는 GLB 저장 완료가 아니므로 백엔드는 WAITING_FOR_MODEL_UPLOAD로 전이한다. 프론트가 파일을 만들고 서버가 실제 GLB를 검증·보존한 뒤 최종 SUCCESS가 된다. AI 가구 자동 추천과 실사 텍스처 복원은 현재 완료 범위가 아니다.

사진 단계 좌표는 원본 사진 내부 X/Y·Z=0이다. imageIndex/sourceVertexId와 원본 표시 크기를 확인하며 재구성 뒤 3D 좌표와 구분한다. 화면 중앙 정렬과 저장하는 원본 좌표를 분리한다. viewerUp만으로 미터 단위·실측 정확도를 보증하지 않는다.

## 비동기 신뢰성

### 명령 전달: Outbox

분석과 보정/재구성 모두 모델 상태 변경과 불변 Outbox payload를 같은 트랜잭션에 커밋한다. Worker는 짧은 선점 트랜잭션 뒤 외부 HTTP 요청을 보낸다.

- 논리 작업의 Idempotency-Key는 재전송에도 동일하다.
- 일시 오류는 백오프로 재시도하고 한도 초과는 DEAD로 처리한다.
- lease와 lock token으로 중단 작업을 재선점하고 이전 Worker의 늦은 기록을 거부한다.
- 보정 성공 뒤 재구성 순서를 보장한다. 외부 접수 후 SENT 반영만 실패한 경우 같은 키로 복구한다.
- callback의 phase·현재 상태·좌표 구조를 대조해 지연된 과거 응답의 결과 덮어쓰기를 막는다.

`SENT`는 AI 서버가 요청을 접수했다는 기록이다. 분석·재구성이 끝났거나 GLB까지 저장됐다는 뜻이 아니다.

at-least-once 전달이며 실제 중복 실행 방지는 AI 수신측의 영속 멱등성 처리까지 맞춰야 한다. 동시성 제한은 단일 백엔드 인스턴스 기준이다. exactly-once나 전역 분산 제한을 주장하지 않는다.

### 완료 결과 회수: 별도 Scheduled Worker

2026-12-03 후속 개선으로 callback 유실을 프론트 재시도 없이 보완한다. `AiResultRecoveryTracker`는 모델 상태·Outbox 저장 트랜잭션에 참여해 `(modelId, phase)`당 하나의 조회 작업을 등록한다. 기존 미완료 작업도 찾아 등록하며, 원자적 등록은 이미 쌓인 실패 횟수·lease·관찰 기한을 초기화하지 않는다.

`AiResultRecoveryWorker`는 Outbox와 다른 스케줄러에서 동작한다. `AiResultRecoveryService`가 짧은 트랜잭션으로 작업을 선점하고, Worker가 트랜잭션 밖에서 AI의 `GET /api/v1/rooms/{aiRoomId}`를 호출한다. 다시 짧은 트랜잭션에서 lease 만료·lock token·모델 ID·`ANALYZE/RECONSTRUCT` 단계·좌표를 확인한 뒤 모델과 조회 작업을 반영한다. 중단된 선점은 lease 만료 후 재선점한다.

| 경로 | 책임 |
|---|---|
| 사용자 API의 일반 GET | DB에 저장된 모델·결과 회수 상태 반환. AI HTTP 호출이나 재시도 초기화 없음 |
| 사용자 API의 POST refresh | 소유권을 확인한 명시적 AI 재조회. 대상 단계가 여전히 미완료라면 EXHAUSTED 조회 작업도 재개 |
| 자동 결과 회수 Worker | 브라우저 요청 없이 DB 작업을 찾아 AI 결과 조회·검증·반영 |
| AI callback | AI가 결과를 능동 통지. 현재 단계·상태 검증 후 반영 |

정상 처리 중 응답은 조회 실패로 누적하지 않는다. 일시적인 조회 실패는 backoff로 재시도하고 연속 실패 한도·전체 관찰 기한을 적용한다. 401/403 등 재시도로 해결되지 않는 응답은 자동 조회를 중단한다. 조회 작업의 `EXHAUSTED`는 **결과 확인을 중단했다는 상태**이며 GPU 계산 실패를 뜻하지 않는다. 모델을 임의로 `FAILED`로 바꾸지 않고 늦은 정상 callback도 받아들인다. 실제 AI 실패와 원인 불명의 기존 `FAILED` 모델은 자동으로 되살리지 않으며, 전달 실패로 기록된 모델만 결과를 확인해 복구할 수 있다.

작업 추적을 시작한 뒤 첫 결과 조회까지 사진 분석은 기본 60초, 보정 후 재구성은 기본 10초를 기다린다. 시연에서 분석보다 일찍 끝난 재구성의 알림을 놓쳤을 때 결과를 더 빨리 가져오기 위한 구분이다. 정상 알림은 도착하는 즉시 반영한다. 분석이 계속 처리 중이면 30초 뒤 다시 조회한다. 재구성은 첫 확인이 제때 이뤄졌을 때만 5초 뒤 한 번 더 조회하고 처음 정한 40초, 70초 일정으로 돌아간다. 첫 확인이 5초 이상 늦어지면 추가 확인을 생략한다. `AI_RESULT_RECOVERY_RECONSTRUCTION_RECHECK_MS=0`이면 일반 간격만 적용한다. [재조회 정책 비교](../performance/recovery/README.md) 워커의 스캔 간격은 기본 5초여서 실제 첫 GET은 유예가 지난 뒤의 스캔에서 발생한다.

완료 알림을 누락시킨 로컬 비교에서 첫 조회 유예만 바꿔 재구성 요청 제출부터 DB의 파일 업로드 대기 전환까지 걸린 시간을 측정했다. 실제 Spring 스케줄러와 H2, HTTP 모의 AI를 쓴 한 쌍의 실행에서 공통 60초는 63.2초, 재구성 10초는 14.3초가 걸렸다. 두 경우 모두 기존 결과를 GET 한 번으로 가져왔고 재구성 POST를 추가로 보내지 않았다. 정상 알림이 도착한 재구성에서는 10초 설정이어도 추가 GET이 없었다.

나머지 기본값은 lease 60초, 전체 관찰 기한 1시간, 연속 조회 실패 5회, 오류 backoff 5초~5분이다. 기존 공통 설정 `AI_RESULT_RECOVERY_GRACE_PERIOD_MS`를 명시하면 두 단계에 적용되고, `AI_RESULT_RECOVERY_RECONSTRUCTION_GRACE_PERIOD_MS`를 추가하면 재구성 유예를 별도로 지정할 수 있다. `AI_RESULT_RECOVERY_ENABLED`는 기본적으로 `AI_PIPELINE_ENABLED`를 따르고, `AI_RESULT_RECOVERY_WORKER_ENABLED=false`로 스케줄 실행만 중단할 수 있다. 실제 값은 [application.yaml](../src/main/resources/application.yaml)과 [설정 클래스](../src/main/kotlin/com/portfolio/backend/domain/model3d/recovery/AiResultRecoveryProperties.kt)를 기준으로 한다. 공개 기본 실행은 AI 파이프라인이 비활성이라 실제 AI를 호출하지 않는다.

이 장치는 AI에 이미 보존된 결과를 회수한다. AI가 결과를 영속 보관하는지, 동일 ID 조회가 가능한지, GPU 연산 자체를 재시작할 수 있는지는 별도 AI 서비스 계약이다.

## 권한·파일·데이터 보존

JWT principal로 호실·공간·작업·파일 소유권을 검사한다. 업로드는 staging과 검증된 자산을 분리하고 동일 완료 요청은 기존 자산을 반환한다. 공개 매물에서 선택된 자산만 공개 경로로 제공한다. 사용자 사진/GLB는 공개 가구 카탈로그와 분리한다.

AI 내부키는 브라우저에 전달하지 않는다. 원본 GET·callback은 내부 인증과 허용 origin을 사용하고 공개 프록시에서 내부 경로를 차단한다. DB는 Flyway V1~V6와 ddl-auto=validate, 자동 baseline 비활성으로 관리한다. V6는 결과 회수 테이블과 모델 실패 원인·단계를 추가하며 기존 모델·자산 ID를 보존한다. 기존 FAILED의 원인을 추측해 채우지 않는다.

기본 [compose.yaml](../compose.yaml)은 공개 저장소만으로 빌드하는 backend/MySQL 구성이다. 웹 포함 compose.prod/compose.aws 예제는 별도 프론트 소스가 필요하다. local_demo.py도 호스트 도구와 형제 AI/FrontEnd 저장소를 전제로 한 팀 시연 보조 도구이며 기본 실행 경로가 아니다. fixture 인증은 테스트 클래스에만 있고 production JAR에 포함하지 않는다.
