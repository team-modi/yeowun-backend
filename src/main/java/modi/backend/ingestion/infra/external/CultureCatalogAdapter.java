package modi.backend.ingestion.infra.external;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ApiCallSource;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiCallLog;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.data.CatalogFetchCriteria;
import modi.backend.ingestion.domain.data.CatalogPage;
import modi.backend.ingestion.domain.external.CultureCatalogClient;
import modi.backend.ingestion.domain.port.ExhibitionCatalogClient;
import modi.backend.ingestion.properties.CatalogFetchProperties;

/**
 * 문화정보원 목록을 수집 정책(app.ingestion.exhibition-catalog)만큼 받는다. 페이지 단위로 부르고 덜 찬 페이지에서 멈추며,
 * 페이지 수의 상한은 {@code ceil(max-items / page-size)}다. 인증키가 없으면 부르지 않고 빈 목록이다.
 * 콜 하나마다 감사 한 행(CULTURE_LIST)을 남기고, 식별자나 제목이 없는 행은 거른다(v1과 같다).
 */
@Component
@RequiredArgsConstructor
public class CultureCatalogAdapter implements CultureCatalogClient {

	private static final Logger log = LoggerFactory.getLogger(CultureCatalogAdapter.class);

	private final ExhibitionCatalogClient catalogClient;
	private final CatalogFetchProperties fetchProperties;
	private final ExternalApiCallLogRecorder callLogRecorder;
	private final Clock clock;

	@Override
	public List<CatalogExhibitionData> fetchAll() {
		if (!catalogClient.isConfigured()) {
			log.info("CULTURE_API_KEY 미설정이라 목록 수집을 건너뜁니다.");
			return List.of();
		}
		CatalogFetchCriteria criteria = fetchProperties.toCriteria();
		List<CatalogExhibitionData> collected = new ArrayList<>();
		for (int pageNo = 1; pageNo <= criteria.maxCalls(); pageNo++) {
			CatalogPage page = fetchPage(criteria, pageNo);
			page.items().stream().filter(CatalogExhibitionData::isPersistable).forEach(collected::add);
			if (!page.isFull(criteria.pageSize())) {
				break;
			}
		}
		return collected;
	}

	private CatalogPage fetchPage(CatalogFetchCriteria criteria, int pageNo) {
		String requestKey = "realmCode=" + criteria.realm().code() + "&page=" + pageNo;
		LocalDateTime calledAt = LocalDateTime.now(clock);
		return ExternalApiErrors.translate("list", () -> {
			try {
				CatalogPage page = catalogClient.fetchPage(criteria, pageNo);
				record(requestKey, ExternalApiOutcome.SUCCESS, calledAt);
				return page;
			} catch (RuntimeException failure) {
				record(requestKey, ExternalApiOutcome.FAILED, calledAt);
				throw failure;
			}
		});
	}

	private void record(String requestKey, ExternalApiOutcome outcome, LocalDateTime calledAt) {
		callLogRecorder.record(ExternalApiCallLog.of(ApiCallSource.INGESTION, ExternalApi.CULTURE_LIST, requestKey,
				outcome, calledAt));
	}
}
