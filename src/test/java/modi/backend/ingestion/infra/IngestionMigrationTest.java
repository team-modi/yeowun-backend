package modi.backend.ingestion.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import modi.backend.TestcontainersConfiguration;
import modi.backend.ingestion.domain.port.ExhibitionCatalogClient;

/**
 * 수집 오케스트레이션 마이그레이션(V64~V67)의 모양과 V67 이어받기 SQL의 동작을 고정한다.
 *
 * <ul>
 *   <li>V64~V66은 새 표와 열만 더하고 v1, v2 표를 지우지 않는다(테이블 drop 없음)</li>
 *   <li>V67은 Flyway가 빈 DB에서 이미 한 번 돌렸다(이 컨텍스트가 떴다는 것). 여기서는 같은 파일을 테스트 트랜잭션 안에서
 *       다시 실행해 v1 진행 행이 있을 때와 없을 때를 본다. 트랜잭션은 끝나면 되돌려 공유 DB에 아무것도 남기지 않는다</li>
 * </ul>
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.exhibition.enrich.scheduling-enabled=false")
@Transactional
class IngestionMigrationTest {

	private static final ClassPathResource RESUME =
			new ClassPathResource("db/migration/V67__ingestion_resume_from_progress.sql");
	private static final LocalDateTime OLD = LocalDateTime.of(2026, 1, 1, 0, 0);

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	DataSource dataSource;

	@MockitoBean
	ExhibitionCatalogClient exhibitionCatalogClient;

	@Test
	@DisplayName("새 표와 시도 번호 열이 생기고 v1, v2 표는 그대로 남는다")
	void 새_표와_열이_생기고_옛_표는_남는다() {
		List<String> tables = jdbc.queryForList("""
				select table_name from information_schema.tables where table_schema = database()
				""", String.class);

		assertThat(tables).contains("exhibition_ingestion", "ingestion_step", "ingestion_step_history", "outbox",
				"dead_letter", "collect_run", "processed_message", "place_hours_snapshot", "external_api_request");
		assertThat(tables).contains("exhibition_progress", "exhibition_outbox", "ingestion_run", "culture_list_snapshot",
				"culture_detail_snapshot", "genre_snapshot", "google_place_snapshot", "external_api_call_log",
				"ingestion_outbox", "ingestion_dead_letter", "ingestion_inbox");
		assertThat(attemptNoColumn("culture_detail_snapshot")).containsExactly("NO", "0");
		assertThat(attemptNoColumn("genre_snapshot")).containsExactly("NO", "0");
	}

	@Test
	@DisplayName("V67: 이어받을 v1 진행 행이 없으면 아무 행도 만들지 않는다")
	void 진행_행이_없으면_아무것도_만들지_않는다() {
		clearProgressAndIngestion();

		runResume();

		assertThat(count("exhibition_ingestion")).isZero();
		assertThat(count("ingestion_step")).isZero();
	}

	@Test
	@DisplayName("V67: PENDING, ENRICHING이고 아직 등록되지 않은 전시만 수집 행 하나와 단계 행 넷을 만들고 v1 표는 바꾸지 않는다")
	void 처리_중이던_미등록_전시만_이어받는다() {
		clearProgressAndIngestion();
		progress("V67-PENDING", "PENDING", true);
		progress("V67-ENRICHING", "ENRICHING", true);
		progress("V67-REGISTERED", "ENRICHING", true);
		registeredExhibition("V67-REGISTERED");
		progress("V67-COMPLETED", "COMPLETED", true);
		progress("V67-FAILED", "FAILED", true);
		progress("V67-NO-LIST", "PENDING", false);
		List<Map<String, Object>> progressBefore = progressRows();

		runResume();

		assertThat(jdbc.queryForList("select external_id from exhibition_ingestion order by external_id", String.class))
				.containsExactly("V67-ENRICHING", "V67-PENDING");
		assertThat(jdbc.queryForList("""
				select step_type, status, attempt_count, attempt_no, next_check_at is not null as due, last_error
				  from ingestion_step where external_id = 'V67-PENDING' order by step_type
				"""))
				.extracting(row -> tuple(row.get("step_type"), row.get("status"), row.get("attempt_count"),
						row.get("attempt_no"), ((Number) row.get("due")).intValue(), row.get("last_error")))
				.containsExactly(
						tuple("DETAIL_COLLECTION", "PENDING", 0, 0, 1, null),
						tuple("GENRE_CLASSIFICATION", "PENDING", 0, 0, 0, null),
						tuple("HOURS_COLLECTION", "PENDING", 0, 0, 0, null),
						tuple("NORMALIZATION", "PENDING", 0, 0, 0, null));
		assertThat(jdbc.queryForObject("select count(*) from ingestion_step where external_id = 'V67-ENRICHING'",
				Integer.class)).isEqualTo(4);
		assertThat(count("ingestion_step")).isEqualTo(8);
		assertThat(progressRows()).isEqualTo(progressBefore);
	}

	@Test
	@DisplayName("V67: 다시 실행해도 행이 늘지 않고, 수집 행이 이미 있는 전시는 건드리지 않는다")
	void 다시_실행해도_같고_이미_있는_수집은_그대로다() {
		clearProgressAndIngestion();
		progress("V67-PENDING", "PENDING", true);
		progress("V67-EXISTING", "PENDING", true);
		jdbc.update("insert into exhibition_ingestion (external_id, created_at) values ('V67-EXISTING', ?)", OLD);
		jdbc.update("""
				insert into ingestion_step (external_id, step_type, status, attempt_count, attempt_no, updated_at)
				values ('V67-EXISTING', 'DETAIL_COLLECTION', 'COMPLETED', 1, 1, ?)
				""", OLD);

		runResume();
		List<Map<String, Object>> afterFirst = jdbc.queryForList("select * from ingestion_step order by external_id, step_type");
		runResume();

		assertThat(jdbc.queryForList("select * from ingestion_step order by external_id, step_type")).isEqualTo(afterFirst);
		assertThat(count("exhibition_ingestion")).isEqualTo(2);
		assertThat(jdbc.queryForObject("select created_at from exhibition_ingestion where external_id = 'V67-EXISTING'",
				LocalDateTime.class)).isEqualTo(OLD);
		assertThat(jdbc.queryForList("select step_type, status from ingestion_step where external_id = 'V67-EXISTING'"))
				.extracting(row -> tuple(row.get("step_type"), row.get("status")))
				.containsExactly(tuple("DETAIL_COLLECTION", "COMPLETED"));
		assertThat(jdbc.queryForObject("select count(*) from ingestion_step where external_id = 'V67-PENDING'",
				Integer.class)).isEqualTo(4);
	}

	/** 공유 DB에 다른 테스트가 남긴 진행 행이 있어도 결과가 흔들리지 않게 트랜잭션 안에서 비운다(끝나면 되돌린다). */
	private void clearProgressAndIngestion() {
		jdbc.update("delete from exhibition_progress");
		jdbc.update("delete from ingestion_step");
		jdbc.update("delete from exhibition_ingestion");
	}

	/** 테스트 트랜잭션의 커넥션으로 실행해 끝나면 함께 되돌린다. */
	private void runResume() {
		ScriptUtils.executeSqlScript(DataSourceUtils.getConnection(dataSource), RESUME);
	}

	private void progress(String externalId, String status, boolean withListSnapshot) {
		jdbc.update("""
				insert into exhibition_progress (external_id, status, created_at, updated_at) values (?, ?, ?, ?)
				""", externalId, status, OLD, OLD);
		if (withListSnapshot) {
			jdbc.update("insert into culture_list_snapshot (external_id, title, first_seen_at, last_seen_at) values (?, ?, ?, ?)",
					externalId, "제목 " + externalId, OLD, OLD);
		}
	}

	private void registeredExhibition(String externalId) {
		jdbc.update("""
				insert into exhibitions (type, external_id, title, exhibition_place_id, start_date, end_date, created_at, updated_at)
				values ('CATALOG', ?, '등록된 전시', 1, '2026-01-01', '2026-12-31', ?, ?)
				""", externalId, OLD, OLD);
	}

	private List<Map<String, Object>> progressRows() {
		return jdbc.queryForList("select * from exhibition_progress order by external_id");
	}

	private int count(String table) {
		return jdbc.queryForObject("select count(*) from " + table, Integer.class);
	}

	private List<String> attemptNoColumn(String table) {
		Map<String, Object> column = jdbc.queryForMap("""
				select is_nullable, column_default from information_schema.columns
				 where table_schema = database() and table_name = ? and column_name = 'attempt_no'
				""", table);
		return List.of(String.valueOf(column.get("is_nullable")), String.valueOf(column.get("column_default")));
	}
}
