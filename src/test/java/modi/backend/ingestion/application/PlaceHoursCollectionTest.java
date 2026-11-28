package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.outbox;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.application.exhibition.contract.PlaceHoursGateway;
import modi.backend.application.exhibition.contract.PlaceRegistrar;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.domain.exhibition.hours.PlaceHoursStatus;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.ingestion.domain.snapshot.PlaceHoursSnapshot;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.messaging.PayloadCodec;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/**
 * 영업시간 단계(여운 전용): 상세 뒤에 장르와 함께 돌고, 정규화가 그 결과를 전시장에 반영한다.
 *
 * <ul>
 *   <li>유료 호출은 장소당 한 번이다. 그 전시장의 영업시간을 이미 조회했으면 부르지 않고 정규화도 덮지 않는다</li>
 *   <li>다시 해도 같은 실패(키 오류 같은)는 영업시간 없이 진행해 등록을 막지 않는다</li>
 * </ul>
 */
class PlaceHoursCollectionTest extends IngestionIntegrationTest {

	@Autowired
	StepExecutionFacade execution;

	@Autowired
	CollectFacade collect;

	@Autowired
	SnapshotRepository snapshots;

	@Autowired
	PlaceRegistrar placeRegistrar;

	@Autowired
	PlaceHoursGateway placeHoursGateway;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	PayloadCodec codec;

	@Test
	void newPlace_isLookedUp_andNormalizationAppliesTheHours() {
		runUpToHours("A1");

		assertThat(execute(command("A1", HOURS_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(faults.callsOf("A1", HOURS_COLLECTION)).isEqualTo(1);
		PlaceHoursSnapshot hours = snapshots.findHours("A1").orElseThrow();
		assertThat(hours.outcome()).isEqualTo(PlaceHoursSnapshot.Outcome.FETCHED);
		assertThat(hours.vendor()).isEqualTo(PlaceHoursVendor.MOCK);
		assertThat(hours.hoursStatus()).isEqualTo(PlaceHoursStatus.SUCCEEDED);
		assertThat(hours.openingHoursText()).contains("10:00 ~ 18:00");

		assertThat(execute(command("A1", NORMALIZATION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		assertThat(placeHours("전시장 A1")).containsEntry("status", "SUCCEEDED").containsEntry("provider", "MOCK")
				.containsEntry("formatted", hours.openingHoursText());
	}

	@Test
	void placeWithHoursAlready_isNotCalled_andItsHoursAreNotOverwritten() {
		tx.executeWithoutResult(status -> {
			long placeId = placeRegistrar.resolveOrCreate("전시장 A1", ExhibitionRegion.SEOUL, "종로구", null, null)
					.exhibitionPlaceId();
			placeHoursGateway.applyHours(placeId, "기존 영업시간", PlaceHoursStatus.SUCCEEDED, PlaceHoursVendor.GOOGLE,
					clock.localNow());
		});
		runUpToHours("A1");

		assertThat(execute(command("A1", HOURS_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		assertThat(execute(command("A1", NORMALIZATION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(faults.callsOf("A1", HOURS_COLLECTION)).isZero();
		assertThat(snapshots.findHours("A1").orElseThrow().outcome()).isEqualTo(PlaceHoursSnapshot.Outcome.EXISTING);
		assertThat(placeHours("전시장 A1")).containsEntry("formatted", "기존 영업시간").containsEntry("provider", "GOOGLE");
	}

	@Test
	void placeNotFound_isRecorded_asNotFound() {
		runUpToHours("A1");
		faults.hoursNotFound();

		execute(command("A1", HOURS_COLLECTION, 1));
		execute(command("A1", NORMALIZATION, 1));

		assertThat(snapshots.findHours("A1").orElseThrow().outcome()).isEqualTo(PlaceHoursSnapshot.Outcome.NOT_FOUND);
		assertThat(placeHours("전시장 A1")).containsEntry("status", "NOT_FOUND").containsEntry("formatted", null);
	}

	@Test
	void permanentFailure_proceedsWithoutHours_andDoesNotBlockRegistration() {
		runUpToHours("A1");
		faults.fail("A1", HOURS_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);

		assertThat(execute(command("A1", HOURS_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		assertThat(execute(command("A1", NORMALIZATION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(snapshots.findHours("A1").orElseThrow().outcome()).isEqualTo(PlaceHoursSnapshot.Outcome.UNAVAILABLE);
		assertThat(jdbc.queryForObject("select count(*) from exhibitions where external_id = 'A1'", Integer.class))
				.isEqualTo(1);
		assertThat(jdbc.queryForList("select h.id from place_hours h join exhibition_place p on p.id = h.exhibition_place_id "
				+ "where p.name = '전시장 A1'")).isEmpty();
		assertThat(jdbc.queryForObject("select result from external_api_request where api = 'hours'", String.class))
				.isEqualTo("FAILED");
	}

	@Test
	void retryableFailure_isReportedForRetry() {
		runUpToHours("A1");
		faults.fail("A1", HOURS_COLLECTION, 1, FakeExternalApis.Kind.RETRYABLE);

		assertThat(execute(command("A1", HOURS_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.FAILED);

		List<Map<String, String>> results = outbox(jdbc, codec, IngestionQueues.RESULTS, "A1");
		assertThat(results.getLast()).containsEntry("stepType", "HOURS_COLLECTION").containsEntry("success", "false")
				.containsEntry("retryable", "true");
		assertThat(snapshots.findHours("A1")).isEmpty();
	}

	private void runUpToHours(String externalId) {
		collect.register(listed(externalId));
		for (StepType step : List.of(DETAIL_COLLECTION, GENRE_CLASSIFICATION)) {
			assertThat(execute(command(externalId, step, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		}
	}

	private Map<String, Object> placeHours(String placeName) {
		return jdbc.queryForMap("select h.status, h.provider, h.formatted from place_hours h "
				+ "join exhibition_place p on p.id = h.exhibition_place_id where p.name = ?", placeName);
	}

	private StepExecutionFacade.Outcome execute(StepCommand command) {
		return execution.execute(UUID.randomUUID().toString(), command);
	}

	private StepCommand command(String externalId, StepType step, int attemptNo) {
		return new StepCommand(externalId, step, attemptNo, clock.localNow().plusSeconds(30));
	}
}
