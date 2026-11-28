package modi.backend.ingestion.domain.external;

import java.util.Optional;

import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.ingestion.domain.data.PlaceHoursResult;

/**
 * 전시장 영업시간 조회 포트. 공급자(구글 또는 mock)는 기존 설정({@code app.exhibition.place-hours.provider})을 따른다.
 * 장소를 찾지 못하면 비어 있고, 실패는 {@link ExternalApiException}.
 */
public interface PlaceHoursClient {

	Optional<PlaceHoursResult> fetch(String placeName, String placeAddr);

	/** 지금 쓰는 공급자. 정준층(place_hours.provider)과 스냅샷에 남는다. */
	PlaceHoursVendor vendor();
}
