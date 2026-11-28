package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/**
 * 기간이 뒤집힌(시작 > 종료) 목록 행은 등록될 수 없으니 수집을 시작하지 않는다(v1과 같음). 원천이 기간을 고쳐 다시 보내면
 * 그때 시작하고, 이미 시작한 전시는 원천이 무엇을 보내도 다시 시작하지 않는다.
 */
class ReversedPeriodTest extends IngestionIntegrationTest {

	private static final LocalDate NOV_1 = LocalDate.of(2026, 11, 1);
	private static final LocalDate DEC_31 = LocalDate.of(2026, 12, 31);

	@Autowired
	CollectFacade collect;

	@Autowired
	IngestionDriver driver;

	@Test
	void reversedPeriod_keepsTheListRowButCallsNoExternalApi() {
		faults.answerCatalog(List.of(withPeriod(listed("R1"), DEC_31, NOV_1)));

		assertThat(collect.collect().created()).isZero();
		driver.runUntilQuiet();

		assertThat(listRow("R1")).containsEntry("start_date", "2026-12-31").containsEntry("end_date", "2026-11-01");
		assertThat(jdbc.queryForObject("select count(*) from exhibition_ingestion", Integer.class)).isZero();
		assertThat(jdbc.queryForObject("select count(*) from outbox", Integer.class)).isZero();
		assertThat(jdbc.queryForObject("select count(*) from dead_letter", Integer.class)).isZero();
		for (StepType stepType : List.of(DETAIL_COLLECTION, GENRE_CLASSIFICATION, HOURS_COLLECTION)) {
			assertThat(faults.callsOf("R1", stepType)).as(stepType.name()).isZero();
		}
	}

	@Test
	void periodFixedBySource_startsThen_andRegistersTheFixedPeriod() {
		faults.answerCatalog(List.of(withPeriod(listed("R1"), DEC_31, NOV_1)));
		collect.collect();
		Object firstSeenAt = listRow("R1").get("first_seen_at");

		faults.answerCatalog(List.of(listed("R1")));
		assertThat(collect.collect().created()).isEqualTo(1);
		driver.runUntilQuiet();

		assertThat(status(jdbc, "R1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(listRow("R1")).containsEntry("start_date", "2026-11-01").containsEntry("end_date", "2026-12-31")
				.containsEntry("first_seen_at", firstSeenAt);
		assertThat(jdbc.queryForObject("select concat(start_date, '~', end_date) from exhibitions where external_id = 'R1'",
				String.class)).isEqualTo("2026-11-01~2026-12-31");
	}

	@Test
	void startedExhibition_isNotStartedAgain_whateverTheSourceSendsLater() {
		faults.answerCatalog(List.of(listed("S1")));
		assertThat(collect.collect().created()).isEqualTo(1);
		driver.runUntilQuiet();
		assertThat(status(jdbc, "S1", NORMALIZATION)).isEqualTo("COMPLETED");

		// 원천이 기간을 뒤집었다가 다른 정상 기간으로 고쳐 보낸다
		faults.answerCatalog(List.of(withPeriod(listed("S1"), DEC_31, NOV_1)));
		assertThat(collect.collect().created()).isZero();
		faults.answerCatalog(List.of(withPeriod(listed("S1"), NOV_1.plusDays(1), DEC_31.plusDays(1))));
		assertThat(collect.collect().created()).isZero();
		driver.runUntilQuiet();

		assertThat(jdbc.queryForObject("select count(*) from exhibition_ingestion where external_id = 'S1'",
				Integer.class)).isEqualTo(1);
		assertThat(faults.callsOf("S1", DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(listRow("S1")).containsEntry("start_date", "2026-11-01").containsEntry("end_date", "2026-12-31");
	}

	private Map<String, Object> listRow(String externalId) {
		return jdbc.queryForMap("select * from culture_list_snapshot where external_id = ?", externalId);
	}

	private static CatalogExhibitionData withPeriod(CatalogExhibitionData data, LocalDate start, LocalDate end) {
		return new CatalogExhibitionData(data.externalId(), data.title(), data.place(), start, end, data.region(),
				data.category(), data.posterUrl(), data.detailUrl(), data.serviceName(), data.gpsX(), data.gpsY(),
				data.sigungu(), data.realmName(), data.areaText());
	}
}
