# 외부 공급처 연동 및 외부 식별자 (D-V41-112·D-V41-67)

- 비상업 조건(`Duet-D15`)으로 **TMDB**, **MusicBrainz**, **AniList** 세 공급처를 동시 개방합니다(`D-V41-112`).
- **Spotify**는 출시 제외(`Duet-D16`)이며 조회·검색·가져오기·저장 모두 거부합니다.
- **TMDB·MusicBrainz**는 목록 검색, 단건 상세 조회, 공급처 확인 자동 등록·자동 승인(`D-V41-67`, `POST /api/v1/external-providers/{provider}/imports`)을 지원합니다.
- **AniList**는 상세 화면 조회 전용(비저장, `Cache-Control: no-store`, `persisted=false`)이며 문의 회신 전까지 기능 플래그 기본값은 OFF(`content.external.anilist.enabled=false`)입니다(`Duet-D18`).
- 외부 API 키·토큰은 환경변수로만 주입하며 저장소에 실제 키를 두지 않습니다.
- 기존 외부 식별자 로컬 조회 경로(`/api/v1/external-content-ids?provider=…&externalId=…`)는 그대로 유지합니다.
