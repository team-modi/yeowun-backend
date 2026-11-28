package modi.backend.ingestion.support;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;

import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.messaging.PayloadCodec;
import modi.backend.ingestion.messaging.StreamName;

/** 테스트용 목록 한 건과 outbox, 단계 행 조회 도우미. */
public final class IngestionFixtures {

	private IngestionFixtures() {
	}

	public static CatalogExhibitionData listed(String externalId) {
		return listed(externalId, "전시장 " + externalId);
	}

	public static CatalogExhibitionData listed(String externalId, String placeName) {
		return listed(externalId, "전시 " + externalId, placeName);
	}

	public static CatalogExhibitionData listed(String externalId, String title, String placeName) {
		return new CatalogExhibitionData(externalId, title, placeName, LocalDate.of(2026, 11, 1),
				LocalDate.of(2026, 12, 31), ExhibitionRegion.SEOUL, ExhibitionCategory.PAINTING,
				"https://mock.example/" + externalId + ".jpg", null, "전시", 126.9, 37.5, "종로구", "미술", "서울");
	}

	public static List<Map<String, String>> outbox(JdbcTemplate jdbc, PayloadCodec codec, StreamName stream) {
		return jdbc.queryForList("select payload from outbox where stream = ? order by id", String.class,
				stream.key()).stream().map(codec::decode).toList();
	}

	public static List<Map<String, String>> outbox(JdbcTemplate jdbc, PayloadCodec codec, StreamName stream,
			String externalId) {
		return jdbc.queryForList("select payload from outbox where stream = ? and aggregate_id = ? order by id",
				String.class, stream.key(), externalId).stream().map(codec::decode).toList();
	}

	public static Map<String, Object> step(JdbcTemplate jdbc, String externalId, StepType step) {
		return jdbc.queryForMap("select * from ingestion_step where external_id = ? and step_type = ?", externalId,
				step.name());
	}

	public static String status(JdbcTemplate jdbc, String externalId, StepType step) {
		return (String) step(jdbc, externalId, step).get("status");
	}

	public static int attemptNo(JdbcTemplate jdbc, String externalId, StepType step) {
		return ((Number) step(jdbc, externalId, step).get("attempt_no")).intValue();
	}
}
