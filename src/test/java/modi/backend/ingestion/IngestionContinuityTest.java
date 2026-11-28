package modi.backend.ingestion;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.application.exhibition.contract.ExhibitionRegistrar;
import modi.backend.application.exhibition.contract.ExhibitionRegistration;
import modi.backend.application.exhibition.contract.PlaceHoursGateway;
import modi.backend.application.exhibition.contract.PlaceRegistrar;
import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.domain.exhibition.genre.GenreProvider;
import modi.backend.domain.exhibition.hours.PlaceHoursStatus;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.infra.snapshot.CultureListSnapshotJpaRepository;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/**
 * 첫 배포 때 기존 데이터와 이어진다(안전 규칙 2, 계획 15-2절). 새 경로는 v1과 같은 목록 스냅샷 표를 쓰고, 코어 등록은 전시 id로 멱등이다.
 *
 * <ol>
 *   <li>v1이 이미 본 전시(목록 스냅샷에 있음)는 수집해도 다시 시작하지 않고, 그 스냅샷도 덮지 않는다</li>
 *   <li>코어에 이미 등록된 전시로 정규화가 돌아도 전시 행 수, 제목, 장르가 그대로다</li>
 *   <li>영업시간이 있는 전시장이면 영업시간 단계가 부르지 않고 정규화가 덮지 않는다</li>
 *   <li>v1이 처리 중이던 전시(V67이 만든 수집 행)는 재지시 주기가 상세부터 지시해 끝까지 간다</li>
 * </ol>
 */
class IngestionContinuityTest extends IngestionIntegrationTest {

	private static final ClassPathResource RESUME =
			new ClassPathResource("db/migration/V67__ingestion_resume_from_progress.sql");
	private static final LocalDateTime V1_TIME = LocalDateTime.of(2026, 11, 1, 1, 0);

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestration;

	@Autowired
	IngestionDriver driver;

	@Autowired
	ExhibitionRegistrar registrar;

	@Autowired
	PlaceRegistrar placeRegistrar;

	@Autowired
	PlaceHoursGateway placeHoursGateway;

	@Autowired
	CultureListSnapshotJpaRepository listSnapshots;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	DataSource dataSource;

	@AfterEach
	void removeV1Progress() {
		jdbc.update("delete from exhibition_progress where external_id like 'CONT-%'");
	}

	@Test
	void exhibitionSeenByV1_isNotStartedAgain_andItsSnapshotIsKept() {
		// 운영 첫 배포의 모양: v1이 목록 스냅샷을 남기고 코어 등록까지 끝낸 전시. 제목은 가짜 외부 API가 장르 호출을 전시 id로 세는 꼴이다
		CatalogExhibitionData seenByV1 = listed("CONT-OLD", "전시 CONT-OLD", "전시장 CONT-OLD");
		tx.executeWithoutResult(status -> {
			listSnapshots.save(CultureListSnapshot.first(seenByV1, V1_TIME));
			registrar.register(registration("CONT-OLD", "전시 CONT-OLD", "사진"), V1_TIME);
		});
		faults.answerCatalog(List.of(listed("CONT-OLD", "원천이 고친 제목", "전시장 CONT-OLD"), listed("CONT-NEW")));

		assertThat(collect.collect().created()).isEqualTo(1);
		driver.runUntilQuiet();

		assertThat(jdbc.queryForList("select external_id from exhibition_ingestion", String.class))
				.containsExactly("CONT-NEW");
		assertThat(jdbc.queryForMap("select title, first_seen_at from culture_list_snapshot where external_id = 'CONT-OLD'"))
				.containsEntry("title", "전시 CONT-OLD").containsEntry("first_seen_at", V1_TIME);
		// 이미 등록된 전시는 외부 API를 한 번도 부르지 않고 커맨드도 내지 않는다. 새 전시는 끝까지 간다
		assertThat(faults.callsOf("CONT-OLD", DETAIL_COLLECTION)).isZero();
		assertThat(faults.callsOf("CONT-OLD", GENRE_CLASSIFICATION)).isZero();
		assertThat(faults.callsOf("CONT-OLD", HOURS_COLLECTION)).isZero();
		assertThat(jdbc.queryForObject("select count(*) from outbox where aggregate_id = 'CONT-OLD'", Integer.class))
				.isZero();
		assertThat(jdbc.queryForObject("select title from exhibitions where external_id = 'CONT-OLD'", String.class))
				.isEqualTo("전시 CONT-OLD");
		assertThat(status(jdbc, "CONT-NEW", NORMALIZATION)).isEqualTo("COMPLETED");
	}

	@Test
	void alreadyRegisteredExhibition_isNotRegisteredAgainNorOverwritten() {
		long existingId = tx.execute(status -> registrar.register(registration("CONT-REG", "원래 제목", "사진"),
				V1_TIME).exhibitionId());
		faults.answerGenre("CONT-REG", "회화·드로잉");

		collect.register(listed("CONT-REG", "전시 CONT-REG", "전시장 CONT-REG"));
		driver.runUntilQuiet();

		assertThat(status(jdbc, "CONT-REG", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(jdbc.queryForList("select id from exhibitions where external_id = 'CONT-REG'", Long.class))
				.containsExactly(existingId);
		assertThat(jdbc.queryForObject("select title from exhibitions where id = ?", String.class, existingId))
				.isEqualTo("원래 제목");
		assertThat(jdbc.queryForMap("select genre_keyword, provider from exhibition_genre where exhibition_id = ?",
				existingId)).containsEntry("genre_keyword", "사진").containsEntry("provider", "MOCK");
	}

	@Test
	void placeWithHours_isNotCalled_andItsHoursAreKept() {
		tx.executeWithoutResult(status -> {
			long placeId = placeRegistrar.resolveOrCreate("전시장 CONT-H", ExhibitionRegion.SEOUL, "종로구", null, null)
					.exhibitionPlaceId();
			placeHoursGateway.applyHours(placeId, "화~일 10:00 ~ 18:00", PlaceHoursStatus.SUCCEEDED,
					PlaceHoursVendor.GOOGLE, V1_TIME);
		});

		collect.register(listed("CONT-H"));
		driver.runUntilQuiet();

		assertThat(status(jdbc, "CONT-H", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(faults.callsOf("CONT-H", HOURS_COLLECTION)).isZero();
		assertThat(jdbc.queryForMap("select h.formatted, h.provider from place_hours h join exhibition_place p "
				+ "on p.id = h.exhibition_place_id where p.name = '전시장 CONT-H'"))
				.containsEntry("formatted", "화~일 10:00 ~ 18:00").containsEntry("provider", "GOOGLE");
	}

	@Test
	void exhibitionInProgressAtV1_isResumedFromDetail() throws Exception {
		// v1이 목록에서 스테이징했지만 아직 등록하지 못한 전시. 목록 스냅샷에 있어 새 경로의 목록 수집은 다시 시작하지 않는다.
		tx.executeWithoutResult(status -> listSnapshots.save(CultureListSnapshot.first(listed("CONT-V1"), V1_TIME)));
		jdbc.update("insert into exhibition_progress (external_id, status, created_at, updated_at) values (?, ?, ?, ?)",
				"CONT-V1", "ENRICHING", V1_TIME, V1_TIME);
		runV67();
		assertThat(status(jdbc, "CONT-V1", DETAIL_COLLECTION)).isEqualTo("PENDING");

		// V67은 DB 시각(now)으로 지시 자리를 기다리게 한다. 시계를 그 뒤로 맞춘다.
		clock.set(LocalDateTime.now(modi.backend.support.time.AppTime.KST).plusMinutes(1));
		orchestration.redispatchOverdueSteps();
		assertThat(status(jdbc, "CONT-V1", DETAIL_COLLECTION)).as("재지시 주기가 상세부터 지시한다").isEqualTo("DISPATCHED");
		driver.runUntilQuiet();

		assertThat(status(jdbc, "CONT-V1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(jdbc.queryForObject("select count(*) from exhibitions where external_id = 'CONT-V1'", Integer.class))
				.isEqualTo(1);
		Map<String, Object> progress = jdbc.queryForMap(
				"select status, updated_at from exhibition_progress where external_id = 'CONT-V1'");
		assertThat(progress).as("v1 표는 읽기만 한다").containsEntry("status", "ENRICHING").containsEntry("updated_at", V1_TIME);
	}

	private void runV67() throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			ScriptUtils.executeSqlScript(connection, RESUME);
		}
	}

	private static ExhibitionRegistration registration(String externalId, String title, String genre) {
		return new ExhibitionRegistration(externalId, title, "전시장 " + externalId, ExhibitionRegion.SEOUL, "종로구", null,
				null, java.time.LocalDate.of(2026, 11, 1), java.time.LocalDate.of(2026, 12, 31),
				ExhibitionCategory.PAINTING, null, null, "전시", "무료", "설명", null, null, null, null, genre,
				GenreProvider.MOCK, null);
	}
}
