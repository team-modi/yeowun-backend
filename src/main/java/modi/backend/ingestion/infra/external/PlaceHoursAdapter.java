package modi.backend.ingestion.infra.external;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ApiCallSource;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiCallLog;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.domain.exhibition.hours.PlaceKey;
import modi.backend.ingestion.domain.data.PlaceHoursResult;
import modi.backend.ingestion.domain.external.PlaceHoursClient;
import modi.backend.ingestion.domain.port.PlaceHoursProvider;

/**
 * 영업시간 조회. 공급자는 기존 선택({@code GooglePlaceConfig}의 @Primary: provider=google이고 키가 있을 때만 구글, 그 밖은 mock)을
 * 그대로 따른다. 구글을 부를 때만 감사 한 행(GOOGLE, 키는 전시장 이름의 정규화 키)을 남긴다(mock은 외부 호출이 아니다).
 */
@Component
@RequiredArgsConstructor
public class PlaceHoursAdapter implements PlaceHoursClient {

	private final PlaceHoursProvider placeHoursProvider;
	private final ExternalApiCallLogRecorder callLogRecorder;
	private final Clock clock;

	@Override
	public Optional<PlaceHoursResult> fetch(String placeName, String placeAddr) {
		return ExternalApiErrors.translate("hours", () -> call(placeName, placeAddr));
	}

	@Override
	public PlaceHoursVendor vendor() {
		return placeHoursProvider.vendor();
	}

	private Optional<PlaceHoursResult> call(String placeName, String placeAddr) {
		if (vendor() != PlaceHoursVendor.GOOGLE) {
			return placeHoursProvider.fetch(placeName, placeAddr);
		}
		LocalDateTime calledAt = LocalDateTime.now(clock);
		try {
			Optional<PlaceHoursResult> fetched = placeHoursProvider.fetch(placeName, placeAddr);
			// 검색 결과 없음은 실패가 아니라 "구글이 그런 장소를 모른다"는 사실이다.
			record(placeName, fetched.isPresent() ? ExternalApiOutcome.SUCCESS : ExternalApiOutcome.NO_DATA, calledAt);
			return fetched;
		} catch (RuntimeException failure) {
			// 실패해도 과금은 이미 일어났을 수 있어 실패도 한 행으로 남긴다.
			record(placeName, ExternalApiOutcome.FAILED, calledAt);
			throw failure;
		}
	}

	private void record(String placeName, ExternalApiOutcome outcome, LocalDateTime calledAt) {
		callLogRecorder.record(ExternalApiCallLog.of(ApiCallSource.INGESTION, ExternalApi.GOOGLE,
				PlaceKey.of(placeName), outcome, calledAt));
	}
}
