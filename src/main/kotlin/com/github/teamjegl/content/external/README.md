# 외부 식별자

외부 제공자 식별자는 `catalog`에서 콘텐츠 등록·수정과 함께 저장합니다. 조회 경로는 `/api/v1/external-content-ids?provider=…&externalId=…`이며, 두 쿼리 값은 URL 인코딩해서 전달합니다. D-V41-18에 따라 식별자만 저장하며 외부 API는 호출하지 않습니다.
