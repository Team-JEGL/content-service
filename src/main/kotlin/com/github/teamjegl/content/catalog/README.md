# catalog 패키지 (예약)

Catalog: 콘텐츠 항목 등록·수정·상하위 관계와 `content.catalog.*` 이벤트 발행(E1-04 다음 단위, 등록·검수는 E1-05). `shared.event.ContentEvents`와 `ContentOutbox`로 같은 트랜잭션에서 이벤트를 남긴다.

구조는 category와 같게 `domain`, `application`, `adapter` 하위 패키지로 나눈다.
