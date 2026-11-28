package modi.backend.ingestion.domain.external;

import java.util.List;

import modi.backend.ingestion.domain.data.CatalogExhibitionData;

/** 문화포털 목록 조회 포트. 하루 한 번 목록 수집이 부른다. 실패는 {@link ExternalApiException}. */
public interface CultureCatalogClient {

	/** 수집 정책(app.ingestion.exhibition-catalog)만큼 목록을 받는다. 인증키가 없으면 빈 목록이다. */
	List<CatalogExhibitionData> fetchAll();
}
