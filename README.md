# content-service

E1-04의 콘텐츠 카탈로그 서비스입니다. Kotlin, Java 25, Spring Boot 4, PostgreSQL/Flyway, Kafka를 사용합니다. 서비스별 DB와 계약을 소유하며 platform-common 패키지 의존성은 없습니다. 공통 스키마(CloudEvent 봉투 1.1.0, PrincipalRef 1.0.0)는 `contracts/events/schemas/`에 사본으로 둡니다.

## 실행과 검증

Java 25와 Docker가 있는 환경에서 `./gradlew build`를 실행합니다. `build`에는 테스트, ktlint, detekt, Kover 80% 검사가 포함됩니다. 통합 테스트는 Testcontainers PostgreSQL과 Kafka, 로컬 HTTP JWKS를 사용합니다.

설정 환경 변수는 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_KAFKA_BOOTSTRAP_SERVERS`, `CONTENT_JWT_ISSUER`입니다. JWKS는 발급자 메타데이터로 찾으며 `CONTENT_JWT_JWK_SET_URI`로 지정할 수 있습니다. `CONTENT_KAFKA_ENABLED=false`이면 outbox 릴레이를 끕니다.

계약은 ai-team `contracts/common-platform/e1-v0.1.0/content-service`의 사본입니다.

| 경로 | 내용 |
| --- | --- |
| `contracts/openapi/content-service.openapi.yaml` | 0.1.0-draft 전체. 이 저장소는 그중 카테고리 API와 콘텐츠 등록·조회·수정을 구현했습니다 |
| `contracts/events/` | `content.catalog.events` 스키마·예시(등록·승인·반려 v1/v2, 수정 v1), E4-01 `content.preference.events` 5종, 봉투 1.1.0, PrincipalRef 1.0.0 |

## Category (E1-04 첫 단위)

카테고리는 데이터입니다. v3 §6.4의 12개 범위(movie, animation, series, music, game, book, sport, exercise, education, travel, experience, custom)는 Flyway V1이 초기 데이터로 넣습니다. 새 카테고리는 코드나 계약을 바꾸지 않고 관리 API로 추가합니다.

| API | 호출 권한 |
| --- | --- |
| `GET /api/v1/categories?parentKey&page&size` | 사용자 토큰과 `content.catalog:read` |
| `POST /api/v1/categories` | 사용자 토큰, `content.category:manage`, MFA(`amr`에 `mfa`) |
| `PATCH /api/v1/categories/{categoryKey}` (`application/merge-patch+json`) | 위와 같음 |

- 목록은 key 오름차순 Offset 페이지입니다. `parentKey`를 주면 직속 하위만, 없으면 전체를 반환합니다. 비활성 카테고리도 `active=false`로 포함합니다.
- 같은 key는 409 `CONTENT_CATEGORY_KEY_EXISTS`, 자신이나 하위로 옮기면 409 `CONTENT_PARENT_CYCLE`, 없는 카테고리는 404 `RESOURCE_NOT_FOUND`입니다.
- 비활성 상위 정책은 **직계 상위 기준**입니다.
  - 새 연결 금지: 없는 상위나 비활성 상위 아래에는 추가하거나 옮길 수 없습니다(400, `errors[].pointer=/parentKey`, `NOT_FOUND`·`INACTIVE`).
  - 기존 연결 유지: 상위가 비활성이 되어도 이미 연결된 하위는 그대로 남고 활성 상태도 바뀌지 않습니다. 같은 상위를 다시 지정하는 PATCH와 이름·활성 변경은 허용합니다.
  - 전파 없음: 조상의 비활성은 하위로 전파하지 않으므로, 활성인 하위 아래에는 새 하위를 추가할 수 있습니다.
  - 비활성화와 새 연결은 같은 계층 lock으로 직렬화합니다. 새 연결이 먼저 커밋되면 기존 연결로 남고, 나중이면 `INACTIVE`로 거부됩니다.
- PATCH는 RFC 7396 병합입니다. `names`는 언어별로 추가·교체하며 삭제할 수 없습니다(계약 스키마가 null 이름을 허용하지 않음). `parentKey: null`은 최상위로 옮깁니다. key는 바꿀 수 없습니다.
- 이름 길이는 JSON Schema `maxLength`와 같이 Unicode 코드 포인트로 셉니다(1~100). PostgreSQL JSONB에 저장할 수 없는 U+0000과 짝 없는 서로게이트는 400(`CHARACTER`)으로 거부합니다.
- 계층 변경은 트랜잭션 advisory lock으로 직렬화하여 동시 이동으로 순환이 생기지 않게 합니다. 순환 검사는 새 상위에서 조상 방향으로 올라가며, 옮기려는 카테고리에 닿으면 바로 멈춥니다. 재귀 CTE의 `UNION`이 반복된 행을 버리므로, DB에 직접 써서 생긴 순환에서도 끝나며 비용은 조상 수에 비례합니다. 이 lock 규약은 애플리케이션 경로에만 적용되므로 DB에 직접 쓰는 작업은 같은 lock을 잡아야 합니다.
- **계층 깊이 상한은 두지 않습니다.** 카테고리는 MFA 관리자만 바꾸는 소량의 데이터이고, 순환 검사는 조상 하나당 기본 키 조회 한 번입니다. 깊이 10,000 체인의 전체 조회를 `CategoryPersistenceTest`가 측정합니다. 계약에도 깊이 제한이나 그에 해당하는 오류 코드가 없습니다.
- 관리 scope의 역할 매핑은 D-B16(미확정)입니다. 지금은 scope, 사용자 토큰, MFA만 검사합니다.
- 사용자 클레임은 원본 JWT에서 형태를 검증합니다. `roles`·`amr`는 비어 있지 않은 문자열 배열, `sid`는 비어 있지 않은 문자열, `auth_time`은 양의 정수여야 하며, 다르면 토큰을 401(`invalid_token`)로 거부합니다. MFA는 `amr` 배열에 `mfa`가 있을 때만 인정합니다.
- 토큰 폐기 유예: 계정 비활성화·탈퇴 뒤에도 이미 발급된 액세스 토큰은 만료 시각(발급 후 최대 15분)까지 유효합니다. 공통 인증 계약(AUTH_INTERFACE)과 같은 동작이며, 이 서비스는 폐기 목록을 조회하지 않습니다.

## Catalog (E1-04 두 번째 단위)

| API | 호출 권한 |
| --- | --- |
| `POST /api/v1/contents` (`Idempotency-Key` 필수) | 사용자 토큰과 `content.catalog:write` |
| `GET /api/v1/contents`, `GET /api/v1/tags` | 사용자 토큰과 `content.catalog:read` |
| `GET /api/v1/contents/{contentId}`, `GET /api/v1/external-content-ids?provider=…&externalId=…` | 사용자 토큰과 `content.catalog:read` |
| `PATCH /api/v1/contents/{contentId}` (`application/merge-patch+json`, `If-Match` 선택) | 사용자 토큰과 `content.catalog:write` |

- 등록 직후 `reviewStatus`는 `PENDING`입니다(D-V41-18: 사용자 등록 → 관리자 검수 → 공개). 검수 API와 대기열은 E1-05에서 구현합니다. `visibility` 기본값은 `PUBLIC`입니다.
- 조회 범위: 등록자 본인과 검수 권한자(`content.review:manage` scope와 MFA)는 모두 볼 수 있습니다. 다른 사용자는 `APPROVED`이면서 `PUBLIC`인 콘텐츠만 볼 수 있습니다. 볼 수 없거나 없는 콘텐츠는 두 상세 조회 경로 모두 404 `CONTENT_NOT_FOUND`입니다. 형식이 잘못된 콘텐츠 UUID는 404이고 잘못된 외부 ID 쿼리 파라미터는 400입니다.
- 수정은 등록자만 할 수 있습니다(Q-09 미확정 부분의 잠정 구현). 볼 수 있지만 남의 콘텐츠이면 403 `AUTH_FORBIDDEN`입니다. 수정해도 검수 상태는 바뀌지 않습니다. `reviewStatus`는 본문에 넣을 수 없습니다(400 `UNKNOWN_PROPERTY`).
- 실제로 바뀐 필드가 있을 때만 `version`을 1 올리고 `item-updated.v1`을 발행합니다. ETag는 `"<version>"`입니다. `If-Match`가 다르면 412 `PRECONDITION_FAILED`, `*`이면 통과합니다.
- 카테고리는 `category_key` 외래 키로 연결합니다. 등록하거나 카테고리를 바꿀 때 없는 카테고리는 400 `NOT_FOUND`, 비활성 카테고리는 400 `INACTIVE`(`/categoryKey`)입니다. 카테고리 행을 `FOR SHARE`로 읽으므로 같은 시점의 비활성화와 직렬화됩니다. 이미 등록된 콘텐츠는 카테고리가 비활성이 되어도 그대로 남습니다.
- 상위 콘텐츠(`parentId`)가 없거나 호출자가 볼 수 없으면 400 `NOT_FOUND`(`/parentId`)입니다. 상위를 바꿀 때는 advisory lock으로 직렬화하고, 새 상위에서 조상 방향으로 올라가며 순환을 검사합니다. 순환이 생기면 409 `CONTENT_PARENT_CYCLE`입니다.
- 잠금 순서는 항상 계층 advisory lock(본문에 `parentId`가 있을 때) → 콘텐츠 행(`FOR NO KEY UPDATE`) → outbox key lock입니다. 행 잠금을 먼저 잡으면 서로를 상위로 지정하는 두 이동이 외래 키 검사에서 교착됩니다. `FOR NO KEY UPDATE`는 다른 행의 외래 키 검사(`FOR KEY SHARE`)를 막지 않습니다.
- `Idempotency-Key`는 UUID v7이며 호출자별로 따로 관리합니다. 같은 키와 같은 본문(멤버 순서 무관)으로 다시 요청하면 최초 201 응답(본문, `Location`, ETag)을 그대로 재현합니다. 최초 등록 결과를 키와 함께 저장하므로 그 뒤에 수정되어도 같은 응답이며, 등록 이벤트를 다시 내지 않습니다. 본문이 다르면 422 `IDEMPOTENCY_KEY_MISMATCH`입니다. 동시에 들어온 재시도는 첫 요청의 트랜잭션이 끝날 때까지 기다립니다.
- 태그는 등록·수정 시 입력 순서와 표기를 유지합니다. PATCH의 `tags` 배열은 기존 배열을 대체하며 빈 배열은 태그를 모두 제거합니다.
- 외부 식별자는 등록·수정 본문의 `externalIds`에 `{provider, id}` 형태로 최대 10개를 받습니다. PATCH에서 생략하면 기존 배열을 유지하고 빈 배열을 보내면 모두 해제합니다. 중복된 조합은 409 `CONTENT_EXTERNAL_ID_EXISTS`입니다. 제공자 API 호출은 없습니다.
- 검색은 내 콘텐츠와 승인된 공개 콘텐츠를 조회하며, `mine=true`이면 내 콘텐츠만 조회합니다. 제목·원제는 대소문자를 구분하지 않고 부분 일치하며, 기본 관련도는 완전 일치, 접두 일치, 부분 일치 순입니다. 태그 자동완성은 호출자가 조회 가능한 콘텐츠의 태그만 표기 그대로 접두 일치시키고 사용 수 내림차순으로 반환합니다.
- 상세 조회·수정·검색 응답은 호출자가 볼 수 없는 상위 콘텐츠의 `parentId`를 `null`로 반환합니다.
- `attributes`는 RFC 7396에 따라 키별로 추가하거나 교체합니다. 계약 스키마가 null 값을 허용하지 않으므로 키를 삭제할 수는 없습니다. 숫자는 정규화하여 비교하므로 `12`와 `12.0`은 같은 값입니다. 병합 결과가 50개를 넘으면 400 `MAX_PROPERTIES`(`/attributes`)이고 아무것도 바뀌지 않습니다.

## 좋아요·후기 (E4-01)

이벤트 스키마와 예시의 기준은 [ai-team 계약 초안 PR #63](https://github.com/Team-JEGL/ai-team/pull/63)입니다.

| API | 호출 권한 |
| --- | --- |
| `GET /api/v1/contents/{contentId}/like` | 사용자 토큰과 `content.catalog:read` |
| `PUT`·`DELETE /api/v1/contents/{contentId}/like` | 사용자 토큰과 `content.catalog:write` |
| `GET /api/v1/contents/{contentId}/reviews?page&size`, `GET …/reviews/{reviewId}` | 사용자 토큰과 `content.catalog:read` |
| `POST …/reviews`, `PATCH …/reviews/{reviewId}` (`application/merge-patch+json`, `If-Match` 선택), `DELETE …/reviews/{reviewId}` | 사용자 토큰과 `content.catalog:write` |

- 좋아요·후기는 `APPROVED`인 콘텐츠를 대상으로 합니다. 콘텐츠가 비공개로 바뀌면 기존 기록을 보존합니다. 작성자는 자기 기록만 조회·삭제할 수 있고, 비공개 콘텐츠에서는 새 기록 생성과 후기 수정이 404입니다. 볼 수 없으면 404 `CONTENT_NOT_FOUND`, 볼 수 있지만 승인 전(본인의 PENDING·REJECTED)이면 409 `CONTENT_NOT_APPROVED`입니다. 승인된 콘텐츠는 다른 검수 상태로 돌아가지 않습니다(E1-05).
- 좋아요는 사용자당 콘텐츠 하나에 1개입니다. `PUT`과 `DELETE`는 멱등이며 둘 다 `{contentId, liked, likeCount}`를 돌려줍니다. 상태가 실제로 바뀔 때만 버전을 올리고 이벤트를 남깁니다. 같은 사용자의 동시 요청도 좋아요 1개와 이벤트 1건만 남깁니다(`ON CONFLICT` 뒤 행 잠금).
- 좋아요 행은 취소 뒤에도 남습니다. 다시 좋아요를 누르면 같은 `likeId`를 쓰고 버전을 이어서 올립니다(E1-D09).
- 후기는 사용자당 콘텐츠 하나에 삭제되지 않은 1개입니다. 이미 있으면 409 `CONTENT_REVIEW_EXISTS`입니다. 본문은 1~2000 코드 포인트입니다.
- 후기 수정·삭제는 작성자만 기한·횟수 제한 없이 할 수 있습니다. 볼 수 있는 다른 사용자의 활성 후기는 403 `AUTH_FORBIDDEN`, 없거나 삭제된 후기는 404 `CONTENT_REVIEW_NOT_FOUND`입니다. 본문과 공개 범위가 같은 수정은 버전과 이벤트를 만들지 않습니다. 이미 삭제한 자기 후기를 다시 삭제하면 204입니다. 삭제는 행을 남기고(`deleted_at`) 버전을 올립니다. 삭제 뒤 다시 쓰면 새 `reviewId`입니다.
- 후기 목록은 작성 시각 내림차순(같으면 `reviewId` 내림차순) Offset 페이지이며 작성자 `PrincipalRef`를 포함합니다. 집계는 조회 가능한 후기만 셉니다.
- 후기 공개 범위는 기본값 `PUBLIC`, 활성 팔로워에게도 보이는 `FOLLOWERS`, 작성자만 보는 `PRIVATE`입니다. 양방향 차단 또는 관계 확인 실패 시 타인의 공개 후기도 숨깁니다. 숨긴 후기와 `hidden_at`이 설정된 후기는 목록·집계에서 제외하고 단건에서는 없는 후기와 동일하게 처리합니다.
- D-V41-46이 기존 이벤트 기반 조회 모델 제안을 대체했습니다. Social 내부 API로 요청마다 작성자를 최대 100명씩 확인합니다. 관계는 저장하지 않으며 서비스 토큰만 캐시합니다.
- `CONTENT_SOCIAL_BASE_URL`은 Social 원점, `CONTENT_SOCIAL_TOKEN_URL`은 인증 서버 토큰 URL입니다. `CONTENT_SOCIAL_CLIENT_ID`(기본 `svc-content`)와 `CONTENT_SOCIAL_CLIENT_SECRET`(kid 포함 RSA 비공개 JWK JSON)으로 client_credentials의 private_key_jwt 인증을 수행합니다. `CONTENT_SOCIAL_BUDGET_MS`(기본 500)는 허가 대기와 토큰 발급을 포함해 목록의 모든 묶음이 공유하는 제한 시간(ms)입니다. 동시에 처리하는 묶음은 `CONTENT_SOCIAL_MAX_CONCURRENT`(기본 32)까지이며 한도에 도달하면 남은 시간만큼 기다립니다. 대기 만료는 `content.social.lookup.permit.timeouts`에 기록하며 미확인 타인 후기는 숨깁니다.
- 모든 프로필에서 `CONTENT_SOCIAL_MAX_CONCURRENT`는 1 이상이어야 합니다.
- 이 저장소는 운영 프로필을 자동으로 활성화하지 않습니다. 운영 배포 시 `SPRING_PROFILES_ACTIVE=prod` 또는 `production`을 지정하세요. 둘 중 하나라도 활성화되면 위의 두 URL과 클라이언트 ID, 클라이언트 비밀값 중 하나라도 비어 있거나 공백뿐이면 기동을 중단합니다. ID를 생략하면 기본값을 사용합니다. 기본·로컬·테스트 환경에서는 운영 프로필 없이 Social 설정을 생략할 수 있습니다.
- 후기 단건 조회·수정·삭제는 요청 가상 스레드에서 `CONTENT_REVIEW_PADDING_MS`(기본 750ms)까지 기다립니다. 이 값은 social 제한 시간보다 커야 합니다. 기본 설정은 타임아웃 이후 DB 작업에 250ms를 남깁니다. 관계 조회와 패딩 중에는 DB 연결을 보유하지 않습니다.

`content.preference.events`(E1-D09 v2 규칙, `data.version` 필수, D-V41-25 전달 규칙):

| type | 파티션 키 | 발행 시점 |
| --- | --- | --- |
| `content.preference.like-added.v1` | `likeId` | 좋아요가 실제로 생김 |
| `content.preference.like-removed.v1` | `likeId` | 좋아요가 실제로 취소됨 |
| `content.preference.review-created.v1` | `reviewId` | 후기 작성(version 1) |
| `content.preference.review-updated.v1` | `reviewId` | 본문 또는 공개 범위가 실제로 바뀜 |
| `content.preference.review-deleted.v1` | `reviewId` | 후기 삭제 |

새 선호 이벤트는 v1부터 `data.version`이 필수입니다. 후기 이벤트에는 `data.visibility`가 필수입니다. 후기 본문은 이벤트에 넣지 않습니다. 소비자는 공개 규칙이 적용되는 API로 읽습니다.

## 이벤트와 Outbox

`content.catalog.events` 계약에는 카테고리 이벤트가 없으므로 카테고리 변경은 이벤트를 남기지 않습니다. 콘텐츠 등록은 `item-registered.v2`, 검수 승인·반려는 `item-approved.v2`·`item-rejected.v2`, 실제 변경이 있는 수정은 `item-updated.v1`을 같은 트랜잭션에서 outbox에 남깁니다. 4종 모두 `contentId`별로 단조 증가하는 `data.version`을 공유합니다(E1-D09).

- `shared.event.ContentEvents`가 봉투 1.1.0 형식의 CloudEvent를 만들고 type에서 topic을 정합니다(`content.catalog.item-registered.v2` → `content.catalog.events`).
- `ContentOutbox.append`는 호출자 트랜잭션 안에서만(`MANDATORY`) `outbox_event`에 씁니다.
- `catalog.application.CatalogEvents`가 이벤트 4종의 생성 경계입니다. 이벤트 ID, `contentId`, `parentId`는 UUID v7이어야 하고, payload의 `contentId`는 봉투의 partition key와 같아야 합니다(`ContentEvents.build`도 확인). 그 밖에 빈 `changedFields`, 등록 이벤트의 `REJECTED`, 형식에 맞지 않는 반려 사유 키와 traceparent도 생성 시점에 거부합니다.
- 같은 key의 순서는 두 단계로 지킵니다. 첫째, 같은 콘텐츠에 대한 쓰기는 행 잠금(`FOR UPDATE`)으로 직렬화합니다. 둘째, `append`는 key별 트랜잭션 advisory lock을 잡습니다. 따라서 같은 key에서 뒤 sequence가 앞 sequence보다 먼저 커밋되지 않습니다. 한 트랜잭션은 key 하나에만 append합니다. 여러 key를 서로 다른 순서로 append하면 advisory lock 데드락이 생길 수 있습니다.
- `ContentOutboxRelay`는 key마다 가장 오래된 미발행 행만 autocommit 문장 하나로 claim합니다(2분 리스, `FOR UPDATE SKIP LOCKED`). Kafka 응답을 기다리는 동안에는 트랜잭션이나 행 잠금을 잡지 않습니다. record key는 `partitionkey`, 헤더는 `content-type: application/cloudevents+json`입니다. 폴링 간격은 `content.kafka.relay-delay-ms`(기본 250)입니다.
- 실패 격리: 전송에 실패하거나 시간이 초과된 행은 1초부터 두 배씩, 최대 5분까지 `next_attempt_at`으로 미뤄집니다. 이때 같은 key의 뒤 행만 막히고 다른 key는 계속 발행됩니다(WARN 로그에 id, key, attempts를 남김). 막힌 key는 `SELECT partition_key, id, attempts, next_attempt_at FROM outbox_event WHERE published_at IS NULL AND attempts > 0 ORDER BY sequence_number`로 확인합니다.
- 재전송: ACK를 받은 뒤 완료 기록에 실패하거나 리스를 잃으면, 리스가 만료된 뒤 같은 CloudEvent ID로 다시 보냅니다(at-least-once). 완료와 실패 기록은 claim token이 맞고 리스가 아직 유효할 때만 반영됩니다(social-service와 같은 조건).
- **전달 보장 범위**
  - 같은 key 안에서 각 이벤트의 **최초 발행 순서**는 sequence 순서입니다.
  - 리스를 넘겨받은 뒤에는, 옛 소유자가 이미 준비한 레코드가 늦게 브로커에 들어갈 수 있습니다. 그러면 이미 발행된 이벤트가 같은 CloudEvent ID로 다음 이벤트보다 뒤에 다시 올 수 있습니다(E1 → E2 → E1). 이것은 늦은 중복이며 새로운 순서 역전은 아닙니다.
  - 소비자는 이벤트 ID로 중복을 제거하고, 엔터티 `version`이 단조 증가하는지 확인해야 합니다.
  - Kafka 트랜잭션 fencing은 쓰지 않습니다. `ContentOutboxRelayClaimTest`가 두 producer로 이 경계를 고정합니다.

## 패키지

`com.github.teamjegl.content` 아래에 기능별로 `domain`, `application`, `adapter`를 둡니다.

| 패키지 | 상태 |
| --- | --- |
| `category` | 구현 |
| `catalog` | 구현(등록·조회·수정·검색, 외부 식별자, 이벤트 생성 경계) |
| `tag` | 구현(태그 자동완성) |
| `preference` | E4-01 좋아요·후기 |
| `external` | DL-CT01 외부 공급처(TMDB·MusicBrainz·AniList) 검색·상세·가져오기 |
| `shared.domain` | 실패 유형, 페이지, UUID v7 |
| `shared.event` | CloudEvent 생성, outbox, Kafka 릴레이 |
| `shared.web` | JWT 검증·권한, RFC 9457 Problem 응답 |

## 외부 공급처 호출 제한 한계 (`external`)

- 외부 공급처 검색·상세·가져오기(`/api/v1/external-providers/*`)는 사용자·공급처·동작 단위로 호출 제한(`content.external.rate-limit.*`)을 적용하며, 초과 시 `429 RATE_LIMITED`(`Retry-After`)를 반환합니다.
- MusicBrainz 직렬화 대기(`content.external.musicbrainz.min-interval-ms`)는 대기 상한(`min(max-wait-ms, timeout-ms)`)을 넘으면 즉시 `503 DEPENDENCY_UNAVAILABLE`(`Retry-After`)를 반환합니다.
- 이 호출 제한과 MusicBrainz 대기는 **인스턴스 내부 메모리** 단위입니다. 다중 인스턴스(수평 확장) 환경에서는 인스턴스 수에 비례해 실질 호출량이 늘어나고 MusicBrainz 합산 호출률이 1 req/s를 넘을 수 있으므로, 다중 인스턴스 배포 시에는 MusicBrainz `min-interval-ms`를 인스턴스 수에 맞게 상향하거나 게이트웨이·공유 저장소(Redis 등) 기반 분산 제한으로 전환해야 합니다. 자세한 정책은 `src/main/kotlin/com/github/teamjegl/content/external/README.md`를 참고하세요.
