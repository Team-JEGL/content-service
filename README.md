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
- 없는 상위나 비활성 상위 아래에는 추가하거나 옮길 수 없습니다(400, `errors[].pointer=/parentKey`, `NOT_FOUND`·`INACTIVE`). 이미 비활성 상위 아래에 있는 하위는 그대로 둡니다.
- PATCH는 RFC 7396 병합입니다. `names`는 언어별로 추가·교체하며 삭제할 수 없습니다(계약 스키마가 null 이름을 허용하지 않음). `parentKey: null`은 최상위로 옮깁니다. key는 바꿀 수 없습니다.
- 계층 변경은 트랜잭션 advisory lock으로 직렬화하여 동시 이동으로 순환이 생기지 않게 합니다.
- 관리 scope의 역할 매핑은 D-B16(미확정)입니다. 지금은 scope와 MFA만 검사합니다.

## 이벤트와 Outbox

`content.catalog.events` 계약에는 카테고리 이벤트가 없으므로 카테고리 변경은 이벤트를 남기지 않습니다. 다음 단위(Catalog)가 바로 쓸 수 있도록 발행 경로는 준비했습니다.

- `shared.event.ContentEvents`가 봉투 1.1.0 형식의 CloudEvent를 만들고 type에서 topic을 정합니다(`content.catalog.item-registered.v1` → `content.catalog.events`).
- `ContentOutbox.append`는 호출자 트랜잭션 안에서만(`MANDATORY`) `outbox_event`에 씁니다.
- `ContentOutboxRelay`가 sequence 순서로 한 건씩 Kafka에 보내고, 브로커 ACK 뒤에 발행 시각을 저장합니다. 재전송 시 같은 CloudEvent ID가 유지되므로 소비자는 ID로 중복을 막습니다. record key는 `partitionkey`, 헤더는 `content-type: application/cloudevents+json`입니다.

## 패키지

`com.github.teamjegl.content` 아래에 기능별로 `domain`, `application`, `adapter`를 둡니다.

| 패키지 | 상태 |
| --- | --- |
| `category` | 구현 |
| `catalog`, `tag`, `search`, `external` | 예약(각 폴더의 README). Catalog·Tag·Search·External ID 단위에서 구현 |
| `shared.domain` | 실패 유형, 페이지, UUID v7 |
| `shared.event` | CloudEvent 생성, outbox, Kafka 릴레이 |
| `shared.web` | JWT 검증·권한, RFC 9457 Problem 응답 |
