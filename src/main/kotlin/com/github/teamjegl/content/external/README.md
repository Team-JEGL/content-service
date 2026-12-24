# 외부 공급처 연동 및 외부 식별자 (D-V41-112·D-V41-67)

- 비상업 조건(`Duet-D15`)으로 **TMDB**, **MusicBrainz**, **AniList** 세 공급처를 동시 개방합니다(`D-V41-112`).
- **Spotify**는 출시 제외(`Duet-D16`)이며 조회·검색·가져오기·저장 모두 거부합니다.
- **TMDB·MusicBrainz**는 목록 검색, 단건 상세 조회, 공급처 확인 자동 등록·자동 승인(`D-V41-67`, `POST /api/v1/external-providers/{provider}/imports`)을 지원합니다.
  - 가져오기 요청의 `categoryKey`는 공급처가 판정한 분류 또는 그 활성 하위 분류만 허용하며, 다른 분류로 덮어쓸 수 없습니다(400 `CATEGORY_MISMATCH` / `UNSUPPORTED`).
  - 가져온 콘텐츠는 항상 `PUBLIC`으로만 등록됩니다. 가져오기 요청에 `visibility: PRIVATE` 등 `PUBLIC` 외의 값이 오면 400 `VALIDATION_FAILED`(pointer `/visibility`, code `ENUM`)으로 거부합니다.
  - 가져온 콘텐츠의 공급처 유래 필드(`categoryKey`, `title`, `originalTitle`, `description`, `parentId`, `releaseDate`, `tags`, `attributes`, `externalIds`)와 공개 범위(`visibility`)는 `PATCH`로 수정할 수 없습니다(409 `CONTENT_IMPORTED_FIELDS_IMMUTABLE`).
  - `tmdb`·`musicbrainz` 외부 식별자는 수동 `POST /api/v1/contents`·`PATCH`로 선점할 수 없으며(400 `IMPORT_ONLY`) 가져오기를 통해서만 저장됩니다. 수동 등록이 반려되면 해당 콘텐츠의 외부 식별자 연결은 즉시 해제됩니다.
- **AniList**는 상세 화면 조회 전용(비저장, `Cache-Control: no-store`, `persisted=false`)이며 문의 회신 전까지 기능 플래그 기본값은 OFF(`content.external.anilist.enabled=false`)입니다(`Duet-D18`).
- 외부 API 키·토큰은 환경변수로만 주입하며 저장소에 실제 키를 두지 않습니다. `CONTENT_EXTERNAL_TMDB_API_KEY`는 TMDB v4 Read Access Token(`Authorization: Bearer …`)으로 전달합니다.
- 기존 외부 식별자 로컬 조회 경로(`/api/v1/external-content-ids?provider=…&externalId=…`)는 그대로 유지합니다.

## 호출 제한 및 다중 인스턴스 한계

- 사용자별·공급처별·동작별 호출 제한(`content.external.rate-limit.*`: `window-seconds`, `search-max-requests`, `detail-max-requests`, `import-max-requests`)을 초과하면 외부 호출 없이 `429 RATE_LIMITED`(`Retry-After`)를 반환합니다.
- MusicBrainz 직렬화 대기(`content.external.musicbrainz.min-interval-ms`)는 대기 상한(`min(max-wait-ms, timeout-ms)`)을 넘으면 즉시 `503 DEPENDENCY_UNAVAILABLE`(`Retry-After`)를 반환합니다.
- **인스턴스 단위 제한의 한계:** 호출 제한과 MusicBrainz 대기는 서비스 **인스턴스 내부 메모리**에서 관리됩니다. 인스턴스를 N개 이상 수평 확장해 운영하면 사용자별 실질 허용량이 최대 N배까지 늘어나고, MusicBrainz 합산 호출률이 1 req/s 정책을 넘을 수 있습니다. 다중 인스턴스 운영 전에는 MusicBrainz `min-interval-ms`를 인스턴스 수에 비례해 늘리거나, 게이트웨이·공유 저장소(Redis 등) 기반 분산 제한으로 전환해야 합니다.
