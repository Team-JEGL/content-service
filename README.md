# content-service

E1-04의 콘텐츠 카탈로그 서비스입니다. Kotlin, Java 25, Spring Boot 4, PostgreSQL/Flyway, Kafka를 사용합니다. 서비스별 DB와 계약을 소유하며 platform-common 패키지 의존성은 없습니다. 공통 스키마(CloudEvent 봉투 1.1.0, PrincipalRef 1.0.0)는 `contracts/events/schemas/`에 사본으로 둡니다.

## 실행과 검증

Java 25와 Docker가 있는 환경에서 `./gradlew build`를 실행합니다. `build`에는 테스트, ktlint, detekt, Kover 80% 검사가 포함됩니다. 통합 테스트는 Testcontainers PostgreSQL과 Kafka, 로컬 HTTP JWKS를 사용합니다.

설정 환경 변수는 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_KAFKA_BOOTSTRAP_SERVERS`, `CONTENT_JWT_ISSUER`입니다. JWKS는 발급자 메타데이터로 찾으며 `CONTENT_JWT_JWK_SET_URI`로 지정할 수 있습니다. `CONTENT_KAFKA_ENABLED=false`이면 outbox 릴레이를 끕니다.

계약은 ai-team `contracts/common-platform/e1-v0.1.0/content-service`의 사본입니다.

| 경로 | 내용 |
| --- | --- |
| `contracts/openapi/content-service.openapi.yaml` | 0.1.0-draft 전체. 이 저장소는 그중 카테고리 API만 구현했습니다 |
| `contracts/events/` | `content.catalog.events` 4종 스키마·예시, 봉투 1.1.0, PrincipalRef 1.0.0 |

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
- 계층 변경은 트랜잭션 advisory lock으로 직렬화하여 동시 이동으로 순환이 생기지 않게 합니다. 순환 검사는 깊이 제한 없이 모든 조상을 확인합니다(재귀 CTE `CYCLE`로 방문 집합 관리). 이 lock 규약은 애플리케이션 경로에만 적용되므로 DB에 직접 쓰는 작업은 같은 lock을 잡아야 합니다.
- 관리 scope의 역할 매핑은 D-B16(미확정)입니다. 지금은 scope, 사용자 토큰, MFA만 검사합니다.
- 사용자 클레임은 원본 JWT에서 형태를 검증합니다. `roles`·`amr`는 비어 있지 않은 문자열 배열, `sid`는 비어 있지 않은 문자열, `auth_time`은 양의 정수여야 하며, 다르면 토큰을 401(`invalid_token`)로 거부합니다. MFA는 `amr` 배열에 `mfa`가 있을 때만 인정합니다.
- 토큰 폐기 유예: 계정 비활성화·탈퇴 뒤에도 이미 발급된 액세스 토큰은 만료 시각(발급 후 최대 15분)까지 유효합니다. 공통 인증 계약(AUTH_INTERFACE)과 같은 동작이며, 이 서비스는 폐기 목록을 조회하지 않습니다.

## 이벤트와 Outbox

`content.catalog.events` 계약에는 카테고리 이벤트가 없으므로 카테고리 변경은 이벤트를 남기지 않습니다. 다음 단위(Catalog)가 바로 쓸 수 있도록 발행 경로는 준비했습니다.

- `shared.event.ContentEvents`가 봉투 1.1.0 형식의 CloudEvent를 만들고 type에서 topic을 정합니다(`content.catalog.item-registered.v1` → `content.catalog.events`).
- `ContentOutbox.append`는 호출자 트랜잭션 안에서만(`MANDATORY`) `outbox_event`에 씁니다.
- `ContentOutboxRelay`가 sequence 순서로 한 건씩 Kafka에 보내고, 브로커 ACK 뒤에 발행 시각을 저장합니다. 재전송 시 같은 CloudEvent ID가 유지되므로 소비자는 ID로 중복을 막습니다. record key는 `partitionkey`, 헤더는 `content-type: application/cloudevents+json`입니다.

Catalog 생산자를 연결하기 전에 다음을 먼저 해야 합니다(독립 리뷰 2284b11f 비블로커).
- 같은 key의 순서: 같은 key 쓰기와 `append`를 같은 트랜잭션에서 직렬화합니다. 그러지 않으면 낮은 sequence를 받은 트랜잭션이 늦게 커밋될 때 다른 트랜잭션이 먼저 발행될 수 있습니다.
- 실패 격리: 전송할 수 없는 행 하나가 전체 릴레이를 막지 않도록 key별 순서를 지키면서 실패 key에 백오프와 복구 경로를 둡니다.
- 재전송 검증: 커밋 역전, 브로커 실패, ACK 뒤 DB 롤백에서 같은 CloudEvent ID로 다시 보내는지 테스트합니다.
- 생성 입력: 타입별 생성 경계에서 UUID v7과 payload `contentId`·봉투 key의 일치를 강제하고 부정 입력을 테스트합니다.

## 패키지

`com.github.teamjegl.content` 아래에 기능별로 `domain`, `application`, `adapter`를 둡니다.

| 패키지 | 상태 |
| --- | --- |
| `category` | 구현 |
| `catalog`, `tag`, `search`, `external` | 예약(각 폴더의 README). Catalog·Tag·Search·External ID 단위에서 구현 |
| `shared.domain` | 실패 유형, 페이지, UUID v7 |
| `shared.event` | CloudEvent 생성, outbox, Kafka 릴레이 |
| `shared.web` | JWT 검증·권한, RFC 9457 Problem 응답 |
