package modi.backend.ingestion.infra.external;

import java.time.Clock;
import java.time.LocalDateTime;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ApiCallSource;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiCallLog;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.ingestion.domain.data.CultureDetailPayload;
import modi.backend.ingestion.domain.external.CultureDetailClient;
import modi.backend.ingestion.domain.port.ExhibitionCatalogClient;

/**
 * 문화정보원 상세 한 건. 응답 시간 초과는 문화정보원 클라이언트의 설정(app.public-data.culture.timeout-seconds)을 따른다.
 * 콜마다 감사 한 행(CULTURE_DETAIL)을 남기고, 실패는 {@link ExternalApiErrors}가 수집의 말로 바꾼다.
 */
@Component
@RequiredArgsConstructor
public class CultureDetailAdapter implements CultureDetailClient {

	private final ExhibitionCatalogClient catalogClient;
	private final ExternalApiCallLogRecorder callLogRecorder;
	private final Clock clock;

	@Override
	public CultureDetailPayload fetch(String externalId) {
		return ExternalApiErrors.translate("detail", () -> call(externalId));
	}

	private CultureDetailPayload call(String externalId) {
		LocalDateTime calledAt = LocalDateTime.now(clock);
		try {
			CultureDetailPayload payload = catalogClient.fetchDetail(externalId);
			record(externalId, ExternalApiOutcome.SUCCESS, calledAt);
			return payload;
		} catch (RuntimeException failure) {
			record(externalId, ExternalApiOutcome.FAILED, calledAt);
			throw failure;
		}
	}

	private void record(String externalId, ExternalApiOutcome outcome, LocalDateTime calledAt) {
		callLogRecorder.record(ExternalApiCallLog.of(ApiCallSource.INGESTION, ExternalApi.CULTURE_DETAIL, externalId,
				outcome, calledAt));
	}
}
