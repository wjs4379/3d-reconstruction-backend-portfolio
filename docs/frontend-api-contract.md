# V2 API 계약: 사진 4장부터 매물의 3D 결과까지

공개 코드의 현재 계약이다. 2026-12-03 후속 개선의 자동 AI 결과 회수와 선택적 `resultRecovery` 필드를 포함한다. 오래된 /api/rooms/**·/api/webhook·임의 S3 URL 결과 등록은 이전 계약이며 현재 일반 업무 경로로 사용하지 않는다. v2는 사용자 API 계약 버전이고 별도 AI의 /api/v1과 번호를 맞추는 의미가 아니다. 예시 ID는 설명용이다.

## 인증과 공간

보호 API에는 Authorization: Bearer 토큰이 필요하다. 실제 Kakao 인가 코드는 POST /api/auth/kakao/code의 {"code":"..."}로 교환하고 GET /api/auth/me로 사용자와 권한을 확인한다. 앱 ID·REST 식별자·서버 Client Secret·등록 callback은 같은 앱 설정이어야 한다. 미설정 제공자는 503이며 production에 테스트 로그인은 없다.

| Method | 경로 | 역할 |
|---|---|---|
| POST / GET | /api/v2/properties | 건물 생성·내 목록 |
| POST | /api/v2/units | 호실 생성 |
| GET | /api/v2/me/units | 내 호실 |
| POST / GET | /api/v2/units/{unitId}/spaces | 호실 안의 공간 생성·목록 |
| POST | /api/v2/locations/resolve | 서버 주소·좌표 확인 |

사용자 ID를 요청에서 임의 지정해 권한을 바꾸지 않는다. 소유자·호실·공간·자산 귀속은 서버에서 확인한다.

## 사진 업로드

POST /api/v2/media/upload-sessions

```json
{"unitId":10,"kind":"IMAGE","contentType":"image/jpeg","sizeBytes":120000}
```

1. 응답의 id/uploadUrl/method/headers/expiresAt을 사용한다. S3 URL을 직접 조립하지 않는다.
2. 지정 URL에 파일을 전송한다. local 모드는 PUT /api/v2/media/upload-sessions/{id}/content, S3 모드는 응답의 임시 URL을 사용한다.
3. POST /api/v2/media/upload-sessions/{id}/complete로 내용 검증 후 MediaAssetView.id를 받는다.
4. 서로 다른 사진 네 장에 대해 반복한다. session ID와 완료 asset ID는 다르다.

서버는 checksum·이미지 표시 크기·EXIF 방향·소유권을 확인한다. 같은 사진을 반복한 분석, 형식·크기 불일치와 다른 호실 자산은 거절한다. 세부 필드는 [MediaDto](../src/main/kotlin/com/portfolio/backend/domain/media/MediaDto.kt)를 본다.

## 분석·상태·보정·재구성

| Method | 경로 | 요청/반환 |
|---|---|---|
| POST | /api/v2/spaces/{spaceId}/models/analyze | imageAssetIds 정확히 네 개 → ManagedModelView |
| GET | /api/v2/spaces/{spaceId}/models | 작업 목록 |
| GET | /api/v2/spaces/{spaceId}/models/{modelId} | 지정 작업 상태·좌표·자산 |
| POST | /api/v2/spaces/{spaceId}/models/{modelId}/reconstruct | 보정 vertices/edges → 재구성 접수 |
| POST | /api/v2/spaces/{spaceId}/models/{modelId}/refresh | 명시적 AI 재조회·대상 단계의 중단된 자동 확인 재개 |

```json
{"imageAssetIds":[41,42,43,44]}
```

결과에는 modelId/spaceId/unitId/status/sourceType/sourceImageAssetIds/assetId/modelUrl/roomData/createdAt/legacyImportRequired와 선택적 `resultRecovery`가 있다. roomData는 객체이며 추가 JSON.parse가 필요 없다. 반환된 modelId를 유지하고 최신 작업만 조회해 진행 작업을 섞지 않는다.

| 상태 | 표시·후속 작업 |
|---|---|
| ANALYZING | 해당 작업 Polling |
| WAITING_FOR_CORRECTION | aiVertices/aiEdges로 사진별 보정 |
| RECONSTRUCTING | 최종 좌표 대기 |
| WAITING_FOR_MODEL_UPLOAD | finalVertices/finalEdges/viewerUp으로 3D 표시·수동 가구 배치·GLB 생성 |
| SUCCESS | 검증·보존된 결과 자산 조회 |
| FAILED | 원인 확인·재시도 판단 |

### DB 조회·수동 refresh·자동 결과 회수의 구분

일반 GET은 저장된 DB 상태를 반환한다. 호출 때마다 AI를 조회하거나 재시도 한도를 초기화하지 않는다. `POST refresh`는 소유권을 확인한 명시적 AI 조회다. `modelId`를 유지하고 해당 AI 작업만 확인하며, 완료 모델·수동 업로드 모델이나 명시적 AI 실패를 새 작업으로 되살리는 API는 아니다.

자동 회수 Worker는 브라우저 없이 DB의 단계별 작업을 읽어 AI 상태를 조회한다. callback이 없어도 분석 결과는 `WAITING_FOR_CORRECTION`, 최종 좌표 결과는 `WAITING_FOR_MODEL_UPLOAD`로 반영한다. 검증된 GLB가 연결되기 전에는 사용자 API의 `SUCCESS`가 아니다. 기존 클라이언트는 일반 GET을 계속 사용하면 되고 Worker를 실행시키는 프론트 타이머를 추가할 필요가 없다.

`resultRecovery`가 `null`이면 등록된 결과 회수 작업이 없다는 뜻이며 정상 완료의 증거는 아니다. 객체가 있으면 다음 필드를 확인한다.

| 필드 | 의미 |
|---|---|
| phase | 조회 대상 `ANALYZE` 또는 `RECONSTRUCT` |
| status | `WAITING`, `CHECKING`, `RESOLVED`, `EXHAUSTED` |
| checkCount | 선점 후 AI 조회를 시도한 누적 횟수 |
| consecutiveFailures | 연속 조회 실패 횟수. 정상 처리 중 응답은 실패가 아님 |
| lastErrorCode / message | 정제된 결과 조회 오류. 해결 뒤에는 null |
| nextCheckAt | 다음 확인 시각. `WAITING` 외에는 null |

`RESOLVED`는 그 단계의 결과 확인이 끝났다는 뜻이며 최종 파일 저장 성공과 다르다. `EXHAUSTED`는 자동 확인 중단 상태다. 예를 들어 `AI_RESULT_ACCESS_DENIED`는 AI 조회 인증 거부, `AI_RESULT_NOT_FOUND`는 대상 작업 미발견, `AI_RESULT_INVALID`는 ID·상태·좌표 오류, `AI_RESULT_TIMEOUT`은 전체 확인 기한 초과다. 조회 중단만으로 GPU 계산 실패나 모델 `FAILED`를 단정하지 않는다. 사용자는 원인을 확인한 뒤 refresh를 명시적으로 요청할 수 있고, 대상 단계가 여전히 미완료라면 자동 확인도 다시 시작한다. 늦은 정상 callback도 처리한다.

서버는 lease·lock token·모델·단계·AI 작업 ID를 대조해 늦은 회수 결과의 덮어쓰기를 막는다. 전달 실패로 명확히 기록된 `FAILED`는 실제 결과가 있을 때 복구할 수 있지만, 원인 불명의 이전 `FAILED`나 AI의 명시적 실패는 자동 복구 대상으로 삼지 않는다. 응답 필드는 [ManagedModelView](../src/main/kotlin/com/portfolio/backend/domain/model3d/ManagedModelController.kt)와 [회수 상태 DTO](../src/main/kotlin/com/portfolio/backend/domain/model3d/recovery/AiResultRecoveryTracker.kt)를 기준으로 한다.

사진 보정은 반환된 전체 vertices/edges에서 시작한다. UUID·imageIndex/sourceVertexId를 보존하고 사진 X/Y 범위·Z=0·같은 사진 내 간선 조건을 지킨다. 화면에서 축소된 좌표를 원본 pixel 좌표로 보내지 않는다. 재구성의 3D 좌표는 별도 좌표계다.

SUCCESS만 확인하지 말고 실제 점·선·방의 표시도 확인한다. 빈 배열을 의미 있는 방으로 판단하지 않는다. 가구 자동 추천은 현재 API에 포함되지 않는다.

## 최종 GLB 저장

업로드 대기 상태에서 방과 가구를 합친 GLB를 만들고 같은 upload-session 절차로 검증한다.

```json
{
  "unitId":10,"kind":"MODEL","contentType":"model/gltf-binary",
  "sizeBytes":250000,"spaceId":20,"modelId":30,
  "sourceImageAssetIds":[41,42,43,44]
}
```

완료 응답의 asset ID와 다시 조회한 모델의 assetId/status=SUCCESS를 확인한다. 서버는 GLB 내용·용량·공간/작업/원본 자산 일치를 확인한다. 임의 외부 modelUrl을 등록하는 구 PUT 경로를 사용하지 않는다. 같은 세션 완료는 확정 자산을 재사용하며 완료 파일 덮어쓰기를 허용하지 않는다.

## 매물·조회

| Method | 경로 | 역할 |
|---|---|---|
| POST | /api/v2/units/{unitId}/listings | 매물 초안 |
| PUT / PATCH | /api/v2/listings/{listingId} | expectedVersion으로 충돌 확인 후 수정 |
| POST | /api/v2/listings/{listingId}/publish | 버전·게시 조건 확인 후 공개 |
| POST | /api/v2/listings/{listingId}/hide | 숨김 |
| POST | /api/v2/listings/{listingId}/complete | 거래 완료 |
| POST | /api/v2/listings/{listingId}/reopen | 거래 재개 |
| GET | /api/v2/listings | 공개 검색 |
| GET | /api/v2/listings/map | 지도 범위 조회 |
| GET | /api/v2/listings/{listingId} | 공개 상세 |
| GET | /api/v2/listings/{listingId}/assets/{assetId} | 해당 매물의 공개 사진·모델 |
| PUT / DELETE | /api/v2/listings/{listingId}/favorite | 관심 매물 |
| POST | /api/v2/listings/{listingId}/inquiries | 문의 |

공간별 modelSelections는 spaceId/selectedModelId/modelAssetId를 함께 지정한다. 서로 다른 작업과 자산을 임의 연결하지 않는다. 버전 충돌 때는 최신 값을 확인하고 사용자 의도에 맞게 다시 처리한다. [ListingDto](../src/main/kotlin/com/portfolio/backend/domain/listing/ListingDto.kt)를 기준으로 필수 필드를 확인한다.

## AI 내부 통신

GET /api/internal/ai/assets/{assetId}/content와 POST /api/internal/ai/webhook는 AI 전용이며 X-AI-Service-Key를 사용한다. 브라우저에 키를 넣거나 공개 프록시로 내부 경로를 열지 않는다. 원본 GET과 callback 양방향 접근이 필요하다.

백엔드의 AI 요청은 /api/v1/rooms/analyze → /api/v1/rooms/{aiRoomId}/correction → /api/v1/rooms/{aiRoomId}/reconstruct다. AI의 room UUID와 사용자 API의 정수 modelId/spaceId를 구분한다. AI 소스·가중치는 별도 팀원 범위로 공개하지 않는다.

결과 회수에는 AI의 `GET /api/v1/rooms/{aiRoomId}`도 필요하다. 이 응답은 요청한 AI 작업의 ID·현재 상태와 단계에 맞는 좌표를 반환해야 한다. 요청 접수 ACK와 결과 조회는 별도다. AI가 작업 기록을 잃었거나 조회를 계속 거절하면 백엔드가 결과를 만들어내지 않고 한도 내 확인 뒤 회수 중단 이유를 남긴다. AI 담당자는 동일 ID의 결과 보존·조회와 서비스 인증을 함께 맞춰야 한다.
