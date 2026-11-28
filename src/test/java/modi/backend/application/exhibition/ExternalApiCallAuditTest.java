package modi.backend.application.exhibition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import modi.backend.TestcontainersConfiguration;
import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.IngestionResult;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.data.CatalogPage;
import modi.backend.ingestion.domain.port.ExhibitionCatalogClient;

/**
 * 외부 호출 감사({@code external_api_call_log}) 검증: 목록 수집이 문화정보원 목록을 부를 때마다 감사 한 행을 남긴다.
 * <p>
 * 감사는 <b>읽기를 바꾸지 않으므로</b> 다른 테스트에 보이지 않는다 — 기록이 통째로 no-op가 돼도 응답도 exhibitions도 그대로다.
 * "실제로 남았는가"를 보는 테스트가 없으면 검증되지 않은 채로 남는다.
 * <p>
 * 감사 행은 수집 목록 어댑터가 문화정보원 포트({@link ExhibitionCatalogClient})를 부른 직후 남기므로, 그 포트만 목으로 두고
 * 어댑터는 실물로 탄다. 하루 한 번의 실행 기록({@code collect_run})은 {@code CollectRunTest}가 시계를 돌려 본다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.ingestion.messaging.auto-delivery=false")
class ExternalApiCallAuditTest {

	private static final AtomicInteger SEQ = new AtomicInteger(1);

	@Autowired
	CollectFacade collectFacade;

	@Autowired
	JdbcTemplate jdbcTemplate;

	@MockitoBean
	ExhibitionCatalogClient exhibitionCatalogClient;

	@Test
	@DisplayName("목록 수집 — 목록 페이지 호출 한 번에 감사 한 행(INGESTION, CULTURE_LIST, SUCCESS)이 남고 새 전시의 수집을 시작한다")
	void collect_목록호출_감사기록() {
		String externalId = nextId();
		given(exhibitionCatalogClient.isConfigured()).willReturn(true);
		given(exhibitionCatalogClient.fetchPage(any(), anyInt()))
				.willReturn(new CatalogPage(List.of(listItem(externalId)), 280));
		long before = countListCalls();

		IngestionResult.Collected collected = collectFacade.collect();

		assertThat(collected.fetched()).isEqualTo(1);
		assertThat(collected.created()).isEqualTo(1);
		assertThat(countListCalls()).isEqualTo(before + 1);
		Map<String, Object> call = latestListCall();
		assertThat(call.get("outcome")).isEqualTo("SUCCESS");
		assertThat((String) call.get("request_key")).endsWith("&page=1");
		assertThat(call.get("called_at")).isNotNull();
	}

	@Test
	@DisplayName("목록 결과 0건 — 부른 호출은 감사 행으로 남고 새로 시작한 수집은 0이다")
	void collect_결과없음_감사는남음() {
		given(exhibitionCatalogClient.isConfigured()).willReturn(true);
		given(exhibitionCatalogClient.fetchPage(any(), anyInt())).willReturn(CatalogPage.none());
		long before = countListCalls();

		IngestionResult.Collected collected = collectFacade.collect();

		assertThat(collected.fetched()).isZero();
		assertThat(collected.created()).isZero();
		assertThat(countListCalls()).isEqualTo(before + 1);
		assertThat(latestListCall().get("outcome")).isEqualTo("SUCCESS");
	}

	// ── 헬퍼 ────────────────────────────────────────────────────────────────────

	private String nextId() {
		return "AUDIT-" + SEQ.getAndIncrement();
	}

	private CatalogExhibitionData listItem(String externalId) {
		LocalDate today = LocalDate.now();
		return new CatalogExhibitionData(externalId, "감사 기록 전시", "시립미술관", today.minusDays(1),
				today.plusDays(10), ExhibitionRegion.SEOUL, ExhibitionCategory.PAINTING, null, null, "기관",
				null, null, null, "전시", "서울");
	}

	private long countListCalls() {
		return jdbcTemplate.queryForObject(
				"select count(*) from external_api_call_log where source = 'INGESTION' and api = 'CULTURE_LIST'",
				Long.class);
	}

	private Map<String, Object> latestListCall() {
		return jdbcTemplate.queryForMap("select * from external_api_call_log "
				+ "where source = 'INGESTION' and api = 'CULTURE_LIST' order by id desc limit 1");
	}
}
