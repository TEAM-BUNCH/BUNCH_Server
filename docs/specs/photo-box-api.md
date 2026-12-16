# 사진함 업로드 클라이언트 계약

사진함 업로드 HTTP API의 경로·요청·응답·오류를 정의한다. 업로드 저장 규칙(한도, 같은 사진 합치기,
처리 순서)은 [사진함 업로드 계약](photo-box.md)을 따른다. 사진 목록·상세·날짜 변경·삭제 API는 이 계약에
포함하지 않는다.

값이 확정되지 않은 항목은 "확정 대기"로 표시했고 기본안으로 구현되어 있다.

## 경로와 인증

```text
POST /api/v1/bunches/{bunchId}/photos
```

- 업로드 대상은 경로의 번치로 고정한다(기능명세서 3.2.1). 업로드 도중 현재 번치를 바꿔도 요청한 번치에 저장한다.
- 앨범에서 고른 사진(3.2.2)과 카메라로 찍은 사진(3.2.3)은 같은 API를 쓴다.
- 요청은 `Authorization: Bearer <access-jwt>`가 필요하다. 가입을 완료한 번치 멤버만 올릴 수 있다.
- 응답은 공통 envelope(`success`, `data`, `error`)를 쓰며 정상 응답은 `200 OK`다. [번들 계약](bundle-api.md)의 공통 규칙과 같다.

## 요청

`Content-Type: multipart/form-data`. **요청 1건에 사진 1장**이다(3.2.2 로직 4).

| 필드 | 형식 | 필수 | 설명 |
| --- | --- | --- | --- |
| `photo` | 파일 | O | 앱이 긴 변 2560px로 줄이고(앱 확인) 위치 정보를 지운 JPEG(형식은 확정 대기). `Content-Type`은 `image/jpeg` |
| `uploadBatchId` | UUID | O | 사진 선택창에서 한 번 고른 사진들에 같은 값. 「다시 시도」로 다시 올려도 원래 값을 유지한다(3.2.2 로직 3 ⑤) |
| `capturedDate` | `yyyy-MM-dd` | 선택 | 앱이 사진 파일 정보에서 뽑은 촬영 현지 날짜. 카메라 촬영은 촬영 시각의 날짜(3.2.3) |
| `capturedTime` | `HH:mm:ss` | 선택 | 촬영 현지 시각. **`capturedDate` 없이 보낼 수 없다** |
| `originalFileHash` | 소문자 hex 64자 | 선택 | 앱이 사진을 고른 시점에 **줄이기 전 원본 파일**의 SHA-256으로 계산한 값. 평면 폼 필드이며 JSON 파트가 아니다. 「다시 시도」로 다시 올려도 같은 값을 보낸다. 값이 있으면 대문자·다른 길이·빈 문자열은 거부한다. 필드를 빼면 기존처럼 줄인 파일의 SHA-256으로 판단한다 |
| `capturedUtcOffset` | `±HH:mm` | 선택 | 촬영한 곳의 UTC 오프셋(예: `+09:00`, 범위 `-12:00`~`+14:00`). 앱이 EXIF `OffsetTimeOriginal`에서 읽고, 앱 안에서 직접 찍은 사진은 기기의 현재 오프셋을 보낸다. 없으면 추천에서 `Asia/Seoul`로 본다 |
| `sourceType` | `CAMERA` / `SCREENSHOT` / `SAVED_IMAGE` / `UNKNOWN` | 선택 | 원본 유형. 앱이 판단한다. `CAMERA`는 EXIF에 `Make`/`Model` 또는 `DateTimeOriginal`이 있거나 앱 안에서 직접 찍은 사진, `SAVED_IMAGE`는 카메라 정보가 없는 저장 이미지, `SCREENSHOT`은 스크린샷으로 판별될 때만, `UNKNOWN`은 앱이 판단하지 못한 경우 |
| `capturedMillis` | 3자리 숫자 `000`~`999` | 선택 | 촬영 시각의 밀리초. `capturedTime`(`HH:mm:ss`)은 초 단위 그대로 두고 밀리초만 따로 보낸다. **`capturedTime` 없이 보낼 수 없다.** 기기가 기록하지 않은 사진은 **필드를 생략**한다(`0`을 채우지 않는다. `0`은 실제로 0밀리초로 기록된 값이다) |
| `deviceModel` | 문자열(저장은 64자까지) | 선택 | 카메라로 찍은 사진의 기기 모델(예: `iPhone15,2`). 같은 기기면 항상 같은 형태로 보낸다. 스크린샷·저장 이미지처럼 모델이 없는 사진은 **필드를 생략**한다(`unknown`이나 현재 폰 모델을 채우지 않는다) |

- 촬영 정보가 없어도 업로드는 성공한다(3.2.2 로직 3 ④). 날짜가 없으면 사진은 「촬영 날짜를 확인할 사진」에 모인다.
- `capturedUtcOffset`과 `sourceType`은 추천 번들 조합이 쓴다(추천 번들 조합 명세 1119: 오프셋은 6장 X4, 원본 유형은 2-1 F5). 보내지 않은 구버전 앱의 업로드도 성공하고, 값은 비어 있다. 빈 문자열은 보내지 않은 것으로 본다.
- `capturedMillis`와 `deviceModel`도 추천 번들 조합이 쓴다(조합 명세 F7, 중복 묶음 R1). 두 값 모두 보내지 않아도 업로드는 성공하고 값은 비어 있다. 빈 문자열은 보내지 않은 것으로 본다. 밀리초는 **숫자 정확히 3자리**(`007`, `123`, `000`)이고, 형식이 틀리면 400이다. `7`처럼 짧은 값은 7밀리초인지 0.7초인지 서버가 구별할 수 없어 받지 않는다. 앱은 정수 밀리초를 3자리로 채워 보낸다. 해상도(R1)는 요청 필드가 아니다. 서버가 새로 저장하는 사진의 이미지에서 읽어 `width`·`height`로 저장하며 응답은 바뀌지 않는다. **기기 모델은 보조 정보라서 값이 이상해도 업로드를 실패시키지 않는다.** 앞뒤의 공백·제어 문자(EXIF 문자열 끝의 NUL 등)는 지우고 저장하고, 지운 뒤에 비었거나 64자를 넘거나 중간에 제어 문자가 있으면 모델만 버리고(`null`) 사진은 정상 저장한다. 서버는 모르는 값을 `0`이나 알 수 없는 기기로 짐작하지 않는다.
- 서버는 `sourceType`을 명세의 값으로 바꿔 저장한다: `CAMERA`→`CAMERA`, `SCREENSHOT`→`SCREENSHOT`, `SAVED_IMAGE`→`SAVED`. `UNKNOWN`은 명세에 없는 값이라 저장하지 않는다(판단 안 됨과 같다). 이 값이 없는 사진을 추천에서 어떻게 볼지는 서버가 추천 입력을 만들 때 정한다.
- 이미 올라온 사진을 다시 올리거나(`ALREADY_UPLOADED`) 다른 멤버가 같은 사진을 올리면(`MERGED`), 기존 사진에 비어 있는 오프셋·밀리초·원본 유형·기기 모델만 새 값으로 채운다(밀리초는 기존 사진에 촬영 시각이 있을 때만). **이미 값이 있으면 바꾸지 않는다.**
- 카메라 촬영(3.2.3)과 번들의 갤러리 가져오기(4.3.7)도 같은 업로드 규칙을 따른다. 앱이 `originalFileHash`를 보내지
  않으면 기존 방식으로 판단한다.
- 위치 정보(EXIF·XMP의 GPS 등)는 앱이 보내기 전에 지운다. 남아 있으면 서버가 거부한다.
- 서버는 보관본을 리사이즈·재인코딩하지 않는다. 다만 `PhotoImageStorage.upload`가 DB 트랜잭션 밖에서
  ImageIO로 EXIF 방향을 반영하고 원본 비율·전체 영역을 유지하는 fit 썸네일을 한 번 동기 생성해
  원본과 함께 R2에 PUT한다. 썸네일은 긴 변 최대 1080px·작은 사진 확대 없음·JPEG 품질 85이며,
  전체 JPEG를 bounded source subsampling으로 읽은 뒤 비율을 유지해 줄인다. 예를 들어 1920x2560은
  810x1080이 된다. 원본 바이트와 원본 `width`·`height`는 변하지 않으며 중앙 crop하지 않는다.
  썸네일 큐는 사용하지 않는다.
- 긴 변 4096px 초과와 30MiB 초과 파일은 거부한다. 서버는 JPEG만 받는다(앱 입력 형식은 JPEG로 고정).

```http
POST /api/v1/bunches/42/photos
Authorization: Bearer <access-jwt>
Content-Type: multipart/form-data; boundary=...

--...
Content-Disposition: form-data; name="photo"; filename="a.jpg"
Content-Type: image/jpeg
...
--...
Content-Disposition: form-data; name="uploadBatchId"

0b5f2c1e-6e2d-4a6c-9a7e-6a1d3f0c9b11
--...
Content-Disposition: form-data; name="capturedDate"

2026-10-03
--...
Content-Disposition: form-data; name="capturedTime"

14:05:09
--...
Content-Disposition: form-data; name="originalFileHash"

f64fdb17c09c54a0775548d2199f43d474bf9b38e9deb42805efabf343e1f743
--...
Content-Disposition: form-data; name="capturedUtcOffset"

+09:00
--...
Content-Disposition: form-data; name="sourceType"

CAMERA
--...
Content-Disposition: form-data; name="capturedMillis"

123
--...
Content-Disposition: form-data; name="deviceModel"

iPhone15,2
--...--
```

## 응답

```json
{
  "success": true,
  "data": {
    "photoId": 1201,
    "result": "STORED"
  },
  "error": null
}
```

| `result` | 의미 | 사진함 변화 |
| --- | --- | --- |
| `STORED` | 새 사진이 저장되었다. 저장 즉시 `READY`다 | 사진 1장 추가 |
| `MERGED` | 다른 멤버가 이미 올린 같은 사진이다. 올린 사람에 내가 추가되었다 | 사진 수 변화 없음 |
| `ALREADY_UPLOADED` | 내가 이미 올린 같은 사진이다 | 변화 없음 |

- 세 경우 모두 `photoId`를 돌려준다. 갤러리에서 가져오기(4.3.7)는 이 `photoId`로 번들에 사진을 넣는다.
- 같은 사진은 **원본 파일이 같은 사진**이다(3.2.2 로직 5). `originalFileHash`가 같은 사진을 같은 번치에서 찾고,
  이미지가 전혀 다르면 합치지 않는다. 메신저로 받은 사진·스크린샷·편집한 사진은 원본이 달라 따로 저장된다.
  `originalFileHash`가 없으면 줄인 파일의 SHA-256으로 판단한다. 자세한 순서는 [사진함](photo-box.md)을 따른다.
- `ALREADY_UPLOADED`도 같은 판단을 따른다. 이미 올라간 기존 사진에는 원본 해시가 없어서 줄인 파일로만 판단한다.
- 같은 요청을 다시 보내도 사진은 1장만 저장된다. `Idempotency-Key`는 쓰지 않는다.

## 오류

앱은 상태 코드로 「다시 시도」 대상을 가린다(3.2.2 상세동작 5).

| 상태 | 코드 | 원인 | 다시 시도 |
| --- | --- | --- | --- |
| 400 | `COMMON_001` | 형식·용량·해상도 초과, 위치 정보 남음, `photo` 누락, UUID·날짜·시각 형식 오류, 날짜 없이 시각만 보냄, `originalFileHash` 형식 오류, `capturedUtcOffset`이 `±HH:mm`(`-12:00`~`+14:00`)이 아님, `capturedMillis`가 3자리 숫자(`000`~`999`)가 아니거나 `capturedTime` 없이 보냄, `sourceType`이 네 값(대문자 정확히)이 아님 | 불가 |
| 401 | `AUTH_001` | 토큰 없음·만료·세션 없음 | 로그인 후 |
| 403 | `AUTH_002` | 번치 멤버가 아님(나간 멤버 포함) | 불가 |
| 403 | `AUTH_015` | 가입이 끝나지 않음 | 불가 |
| 404 | `RESOURCE_001` | 번치 없음 | 불가 |
| 409 | `PHOTO_001` | 번치 사진 1,000장 도달 (새 사진만, 합치기는 허용) | 불가 |
| 409 | `PHOTO_002` | 이 번치에서 오늘(`Asia/Seoul` 자정 기준) 100장 도달. 번치마다 따로 센다 | 불가 |
| 409 | `PHOTO_003` | 같은 `uploadBatchId`로 50장 도달 | 불가 |
| 503 | `PHOTO_007` | 이미지 저장소 일시 장애 | **가능** |

- 400의 구체적인 이유는 응답에 담지 않는다. 앱은 이유를 나누어 보여주지 않는다(3.2.2 상세동작 4).
- 한도를 넘는 사진만 거부하고 나머지는 저장한다. 예: 990장인데 20장을 올리면 10장은 `STORED`, 10장은 `409 PHOTO_001`이다.
- 업로드 도중 번치를 나가면 이후 요청은 `403 AUTH_002`다. 이미 올라간 사진의 정리는 번치 이탈 정리(3.6.1)가 맡는다.

## 서버 한도

- 요청 크기: 기존 서블릿 `multipart` 정책은 파일 30MB, 요청 31MB이며, 한도를 넘으면 이미지 검사에
  닿기 전에 `400 COMMON_001`로 거부된다. multipart 파싱의 디스크 임시파일 임계값은 기본 서블릿 정책을
  따르고 이 계약에서 별도 메모리 설정을 추가하지 않는다. 가입 프로필 사진과 번치 이미지는 코드의
  5MiB 검사를 그대로 유지한다.
- `ImageUploadLimiter`는 사진 `inspect`·upload와 프로필 정제·PUT를 합쳐 프로세스 전체 2개 permit으로
  제한한다. 따라서 애플리케이션이 보유하는 업로드 바이트는 최대 60MiB이며, 동시 요청 수를 별도 설정값으로
  약속하지 않는다. 가입 fingerprint의 기존 5MiB 읽기는 이 경계 전에 발생할 수 있다.

## Presigned URL 직접 업로드 (신규 권장 경로)

구버전 앱 호환을 위해 위 `POST /api/v1/bunches/{bunchId}/photos` (`multipart/form-data`)는 유지하고,
신버전 앱은 아래 3단계 비동기 업로드 경로를 사용한다.

### 1. Presigned PUT 발급 (`POST /api/v1/bunches/{bunchId}/photos/presign`)

`Content-Type: application/json`. 사진 1장마다 호출한다.

| 필드 | 형식 | 필수 | 설명 |
| --- | --- | --- | --- |
| `uploadBatchId` | UUID | O | 기존 multipart와 동일 |
| `contentType` | String | O | `image/jpeg`만 허용 |
| `contentLength` | Long | O | 줄인 JPEG의 정확한 바이트 크기 (`1` ~ `31,457,280`) |
| `fileHash` | 소문자 hex 64자 | 선택 | 줄인 JPEG의 SHA-256. 보내면 선중복 판별 및 R2 `x-amz-checksum-sha256` 무결성 검증에 사용한다 |
| `capturedDate`, `capturedTime`, `originalFileHash`, `capturedUtcOffset`, `sourceType`, `capturedMillis`, `deviceModel` | 기존과 동일 | 선택 | 기존 multipart 폼 필드와 동일한 형식·검증 규칙 적용 |

- **신규 업로드 응답** (`status = PRESIGNED`):

```json
{
  "success": true,
  "data": {
    "status": "PRESIGNED",
    "uploadId": "c1f8a2f2-4a2e-4f1b-9c3d-1f4e5d6a7b8c",
    "presignedUrl": "https://...r2.cloudflarestorage.com/.../staging/photos/...jpg?...",
    "headers": {
      "Content-Type": "image/jpeg",
      "Content-Length": "123456",
      "x-amz-checksum-sha256": "..."
    },
    "expiresAt": "2026-12-11T00:10:00Z",
    "photoId": null,
    "result": null
  },
  "error": null
}
```

- **선중복 단축 응답** (`fileHash`가 같은 번치에 이미 존재할 때, R2 PUT 및 `complete` 생략):
  - `status`: `"READY"`, `photoId`: 기존 사진 ID, `result`: `"MERGED"` 또는 `"ALREADY_UPLOADED"` (`uploadId`, `presignedUrl`, `headers`, `expiresAt`는 `null`)

### 1-1. 일괄 Presigned PUT 발급 (`POST /api/v1/bunches/{bunchId}/photos/presign/batch`)

`Content-Type: application/json`. 한 번에 **1~50장**까지 요청할 수 있다.

```json
{
  "uploadBatchId": "0b5f2c1e-6e2d-4a6c-9a7e-6a1d3f0c9b11",
  "photos": [
    {
      "clientKey": "photo-0",
      "contentType": "image/jpeg",
      "contentLength": 123456,
      "fileHash": "f64fdb17c09c54a0775548d2199f43d474bf9b38e9deb42805efabf343e1f743",
      "capturedDate": "2026-10-03",
      "capturedTime": "14:05:09"
    }
  ]
}
```

- `clientKey`: 요청과 응답의 사진을 1:1로 매칭하기 위해 호출 측이 전달하는 식별 문자열(응답에 그대로 반환).
- **전체 요청 거부**(HTTP 4xx): `photos`가 비었거나 50장 초과(`400 COMMON_001`), 비인증(`401 AUTH_001`), 번치 없음(`404 RESOURCE_001`), 비멤버(`403 AUTH_002`), 가입 미완료(`403 AUTH_015`).
- **부분 실패·순서 보장 응답**(`200 OK`, `{ "results": [ ... ] }`): 요청의 `photos` 순서대로 항목마다 결과를 반환한다. 한 장이 실패해도 나머지 사진은 정상 처리된다.
  - 항목 필드: `clientKey`, `status`(`PRESIGNED` | `READY` | `FAILED`), `uploadId`, `presignedUrl`, `headers`, `expiresAt`, `photoId`, `result`, `errorCode`.
  - 입력 검증 오류(`COMMON_001`), 번치·하루·묶음 한도 초과(`PHOTO_001`·`PHOTO_002`·`PHOTO_003`), 서명 실패(`PHOTO_007`)는 해당 사진부터 `status: "FAILED"`, `errorCode`로 반환한다.
  - 한도 집계는 기존 저장 건수와 같은 요청 내 앞선 성공 건을 누적 계산한다. 따라서 한도 초과가 시작된 정확한 위치의 사진부터 `PHOTO_001`·`PHOTO_002`·`PHOTO_003`을 확인할 수 있다(`ALREADY_UPLOADED`는 한도를 소비하지 않는다).
- **선중복 단축**: `fileHash`가 같은 번치에 이미 존재하면 R2 PUT 없이 `status: "READY"`, `photoId`, `result: "MERGED" | "ALREADY_UPLOADED"`를 즉시 반환한다(`uploadId`, `presignedUrl`, `headers`, `expiresAt`는 `null`).
- **재요청 동작**: 같은 `uploadBatchId`로 다시 요청하면 단건 `presign`과 동일하게 새 `uploadId`를 발급한다. 이미 저장 완료된 사진은 `fileHash` 선중복으로 `READY`가 반환된다.
- **URL 유효시간(`expiresAt`)**: 일괄 발급의 Presigned PUT 유효시간은 **6시간**이다(단건 `presign`은 10분 유지). `fileHash`를 함께 보내면 `x-amz-checksum-sha256`까지 서명에 묶이므로 가능하면 항상 포함한다.

### 2. R2 직접 업로드 (`PUT <presignedUrl>`)

- **주의**: 앱의 공통 API 인터셉터가 붙이는 `Authorization: Bearer <access-jwt>` 헤더를 **반드시 제거**한 별도 HTTP 클라이언트로 전송한다. (추가 헤더가 붙으면 R2 SigV4 서명이 깨져 `403`이 반환된다.)
- `presign` 응답의 `headers` 맵을 값 변경 없이 그대로 포함해 바이트를 `PUT`한다.
- URL 만료(`expiresAt`, 단건 10분 / 일괄 6시간)로 `403`이 반환되면 `presign` 또는 `presign/batch`부터 다시 발급받는다(`uploadBatchId`·`originalFileHash` 유지).

### 3. 업로드 완료 통보 (`POST /api/v1/bunches/{bunchId}/photos/complete`)

요청: `{ "uploadId": "<UUID>" }`

- 서버는 세션 소유권·만료 여부를 확인하고 R2 `HEAD`로 실제 파일 존재 및 `Content-Length`/`Content-Type` 일치를 검증한 뒤, 백그라운드 변환·분석 잡(`AsyncJob`)을 등록하고 즉시 응답한다.
- 이미 `PROCESSING`·`READY`·`FAILED` 상태이면 같은 상태를 멱등 반환한다(R2 PUT을 다시 하지 말고 `complete`만 재시도).
- 응답:

```json
{
  "success": true,
  "data": {
    "uploadId": "c1f8a2f2-4a2e-4f1b-9c3d-1f4e5d6a7b8c",
    "status": "PROCESSING",
    "photoId": null,
    "result": null,
    "errorCode": null
  },
  "error": null
}
```

### 3-1. 일괄 업로드 완료 통보 (`POST /api/v1/bunches/{bunchId}/photos/complete/batch`)

요청: `{ "uploadIds": ["<UUID>", "..."] }` (최소 **1개**, 최대 **50개**)

- **전체 요청 거부**(HTTP 4xx): `uploadIds`가 비었거나 50개 초과(`400 COMMON_001`), 비인증(`401 AUTH_001`), 번치 없음(`404 RESOURCE_001`), 비멤버(`403 AUTH_002`), 가입 미완료(`403 AUTH_015`).
- **부분 실패·멱등 응답**(`200 OK`, `{ "uploads": [ ... ] }`): 중복 제거 후 요청 순서대로 각 `uploadId`의 `PhotoUploadStatusResponse(uploadId, status, photoId, result, errorCode)`를 반환한다.
  - 한 장이 실패해도(소유 세션 없음 `RESOURCE_001`, 만료·R2 미업로드·크기/형식 불일치 `COMMON_001`, R2 일시 오류 `PHOTO_007`) 나머지 `uploadId`는 정상 처리한다.
  - `PRESIGNED` 전 검증에서 실패한 세션은 DB 상태를 `PRESIGNED`로 유지하므로, 클라이언트가 R2 업로드/네트워크 복구 후 재시도할 수 있다.
  - 이미 `PROCESSING`·`READY`·`FAILED` 상태인 `uploadId`가 섞여 있어도 오류 없이 현재 상태를 그대로 반환한다(R2 `HEAD` 생략).

- **자동 확정 (`PhotoUploadSessionSweeper`) 및 동시 업로드 한도**:
  - 앱이 백그라운드에서 R2 `PUT`만 마치고 종료되어 `complete`/`complete/batch`를 호출하지 못해도, 서버 스케줄러가 생성 후 일정 시간(30초)이 지난 `PRESIGNED` 세션을 주기적으로 R2 `HEAD` 확인해 파일이 올라와 있으면 자동으로 `PROCESSING`으로 전환하고 비동기 저장을 진행한다. 이후 앱이 `complete/batch`를 다시 호출해도 현재 상태가 멱등 반환된다.
  - `expiresAt + 유예 시간(10분)`이 지나도록 유효한 파일이 없으면 `FAILED`(`COMMON_001`)로 정리하며, 잘못된 잔여 staging 객체가 있으면 삭제한다(R2 일시 장애 시에는 실패 처리하지 않고 다음 주기에 재시도한다).
  - `PRESIGNED` 세션은 발급 시점에 한도를 선차감하지 않는다. 두 기기에서 동시에 `presign`을 통과해 비동기 확정 시점에 한도를 넘긴 후발 사진은 즉시 `FAILED`(`PHOTO_001`·`PHOTO_002`·`PHOTO_003`)로 기록되고 staging 파일이 삭제된다(두 기기가 동일 해시 사진을 올린 경우라면 `READY`·`ALREADY_UPLOADED`로 처리된다).

### 4. 처리 상태 조회 (`GET .../uploads/{uploadId}`, `GET .../uploads?ids=...`)

- 단건: `GET /api/v1/bunches/{bunchId}/photos/uploads/{uploadId}`
- 다건(최대 50개): `GET /api/v1/bunches/{bunchId}/photos/uploads?ids=uuid1,uuid2,...` (요청 순서대로 본인의 세션만 반환)
- `status` 값:
  - `PRESIGNED`: R2 PUT 대기 중
  - `PROCESSING`: 백그라운드 검증·WebP 변환 중
  - `READY`: 저장 완료 (`photoId`, `result`: `STORED` / `MERGED` / `ALREADY_UPLOADED` 포함)
  - `FAILED`: 실패 (`errorCode`: `COMMON_001` 등 재시도 불가, `PHOTO_007`이면 재시도 가능)
