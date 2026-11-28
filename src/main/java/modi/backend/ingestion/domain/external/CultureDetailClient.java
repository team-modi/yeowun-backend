package modi.backend.ingestion.domain.external;

import modi.backend.ingestion.domain.data.CultureDetailPayload;

/** 문화포털 상세 조회 포트. 실패는 {@link ExternalApiException}. */
public interface CultureDetailClient {

	CultureDetailPayload fetch(String externalId);
}
