package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.attemptNo;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.outbox;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static modi.backend.ingestion.support.IngestionFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.ingestion.domain.orchestration.IngestionOrchestrator;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.PayloadCodec;
import modi.backend.ingestion.messaging.StreamName;

/** 오케스트레이터: 상세 → (장르, 영업시간 동시) → 정규화 및 저장, 재시도와 응답 기한, 동시 지시 상한. */
class OrchestrationTest extends IngestionIntegrationTest {

	/** 상세 단계의 응답 기한(app.ingestion.steps.detail-collection.timeout). */
	private static final Duration DETAIL_TIMEOUT = Duration.ofSeconds(305);

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestrator;

	@Autowired
	IngestionOrchestrator ingestionOrchestrator;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	PayloadCodec codec;

	@Test
	void register_createsFourSteps_andDispatchesDetailOnly() {
		assertThat(collect.register(listed("A1"))).isTrue();
		assertThat(collect.register(listed("A1"))).isFalse();

		assertThat(jdbc.queryForObject("select count(*) from ingestion_step where external_id = 'A1'", Integer.class))
				.isEqualTo(4);
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("PENDING");
		assertThat(outbox(jdbc, codec, IngestionQueues.commandOf(StepType.DETAIL_COLLECTION))).singleElement()
				.satisfies(fields -> assertThat(fields).containsEntry("externalId", "A1").containsEntry("attemptNo", "1"));
	}

	@Test
	void detailCollected_dispatchesGenreAndHoursTogether() {
		collect.register(listed("A1"));

		orchestrator.receiveResult(success("A1", DETAIL_COLLECTION, 1));

		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("DISPATCHED");
		assertThat(status(jdbc, "A1", HOURS_COLLECTION)).isEqualTo("DISPATCHED");
		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("PENDING");
		assertThat(outbox(jdbc, codec, new StreamName("collect.cmd.genre"))).hasSize(1);
		assertThat(outbox(jdbc, codec, new StreamName("collect.cmd.hours"))).hasSize(1);
		assertThat(outbox(jdbc, codec, new StreamName("collect.cmd.normalize"))).isEmpty();
	}

	@Test
	void normalization_isDispatchedOnce_afterBothGenreAndHours() {
		collect.register(listed("A1"));
		orchestrator.receiveResult(success("A1", DETAIL_COLLECTION, 1));

		orchestrator.receiveResult(success("A1", GENRE_CLASSIFICATION, 1));
		assertThat(status(jdbc, "A1", NORMALIZATION)).as("영업시간을 기다린다").isEqualTo("PENDING");

		orchestrator.receiveResult(success("A1", HOURS_COLLECTION, 1));
		orchestrator.receiveResult(success("A1", HOURS_COLLECTION, 1));

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("DISPATCHED");
		assertThat(outbox(jdbc, codec, new StreamName("collect.cmd.normalize"))).hasSize(1);
	}

	@Test
	void onlyHoursHalted_keepsNormalizationWaiting_untilHoursIsReprocessed() {
		collect.register(listed("A1"));
		orchestrator.receiveResult(success("A1", DETAIL_COLLECTION, 1));
		orchestrator.receiveResult(success("A1", GENRE_CLASSIFICATION, 1));

		orchestrator.receiveResult(failure("A1", HOURS_COLLECTION, 1, false, "hours 500 exhausted"));
		assertThat(status(jdbc, "A1", HOURS_COLLECTION)).isEqualTo("HALTED");
		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("PENDING");
		assertThat(outbox(jdbc, codec, IngestionQueues.DEAD_LETTERS, "A1")).singleElement()
				.satisfies(fields -> assertThat(fields).containsEntry("stepType", "HOURS_COLLECTION"));

		tx.executeWithoutResult(status -> ingestionOrchestrator.resume("A1", HOURS_COLLECTION, clock.localNow()));
		orchestrator.receiveResult(success("A1", HOURS_COLLECTION, 2));

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("DISPATCHED");
	}

	@Test
	void resultsGoToOneQueue() {
		assertThat(IngestionQueues.RESULTS).isEqualTo(new StreamName("collect.step-results"));
	}

	@Test
	void normalizationCompleted_emitsRegisteredOnce_evenWhenSuccessRepeats() {
		completeUpToNormalize("A1");

		orchestrator.receiveResult(success("A1", NORMALIZATION, 1));
		orchestrator.receiveResult(success("A1", NORMALIZATION, 1));

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(registeredEvents.externalIds()).containsExactly("A1");
	}

	@Test
	void timeout_redispatches_untilLimit_thenDead() {
		collect.register(listed("A1"));

		for (int attempt = 2; attempt <= 4; attempt++) {
			clock.advance(DETAIL_TIMEOUT);
			orchestrator.redispatchOverdueSteps();
			assertThat(attemptNo(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo(attempt);
		}
		clock.advance(DETAIL_TIMEOUT);
		orchestrator.redispatchOverdueSteps();

		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("HALTED");
		assertThat(step(jdbc, "A1", DETAIL_COLLECTION).get("last_error")).isEqualTo("TIMEOUT");
		assertThat(outbox(jdbc, codec, IngestionQueues.commandOf(StepType.DETAIL_COLLECTION))).hasSize(4);
	}

	@Test
	void retryableFailure_waitsBackoff_thenRedispatched() {
		collect.register(listed("A1"));

		orchestrator.receiveResult(failure("A1", DETAIL_COLLECTION, 1, true, "503"));
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("RETRY_WAITING");

		clock.advance(Duration.ofSeconds(4));
		orchestrator.redispatchOverdueSteps();
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("RETRY_WAITING");

		clock.advance(Duration.ofSeconds(1));
		orchestrator.redispatchOverdueSteps();
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");
		assertThat(attemptNo(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo(2);
	}

	@Test
	void lateFailureAfterRedispatch_isIgnored_butLateSuccessIsAccepted() {
		collect.register(listed("A1"));
		collect.register(listed("A2"));
		clock.advance(DETAIL_TIMEOUT);
		orchestrator.redispatchOverdueSteps();

		orchestrator.receiveResult(failure("A1", DETAIL_COLLECTION, 1, false, "late 400"));
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");

		orchestrator.receiveResult(success("A2", DETAIL_COLLECTION, 1));
		assertThat(status(jdbc, "A2", DETAIL_COLLECTION)).isEqualTo("COMPLETED");
		assertThat(status(jdbc, "A2", GENRE_CLASSIFICATION)).isEqualTo("DISPATCHED");
	}

	@Test
	void failureFromBeforeResume_isIgnored() {
		collect.register(listed("A1"));
		orchestrator.receiveResult(failure("A1", DETAIL_COLLECTION, 1, false, "400"));
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("HALTED");

		tx.executeWithoutResult(status -> ingestionOrchestrator.resume("A1", DETAIL_COLLECTION, clock.localNow()));
		assertThat(attemptNo(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo(2);
		assertThat(step(jdbc, "A1", DETAIL_COLLECTION).get("attempt_count")).isEqualTo(1);

		orchestrator.receiveResult(failure("A1", DETAIL_COLLECTION, 1, false, "400 again (old)"));
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");
	}

	@Test
	void lateSuccessAfterHalt_revivesStep_andContinues() {
		collect.register(listed("A1"));
		for (int i = 0; i < 4; i++) {
			clock.advance(DETAIL_TIMEOUT);
			orchestrator.redispatchOverdueSteps();
		}
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("HALTED");

		orchestrator.receiveResult(success("A1", DETAIL_COLLECTION, 4));

		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("COMPLETED");
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("DISPATCHED");
	}

	@Test
	void inFlightLimit_holdsExtraItemsReady_andDispatchesWhenRoomFrees() {
		for (int i = 0; i < 15; i++) {
			collect.register(listed("C" + i));
		}
		assertThat(countDetail("DISPATCHED")).isEqualTo(10);
		assertThat(jdbc.queryForObject("select count(*) from ingestion_step where step_type = 'DETAIL_COLLECTION' "
				+ "and status = 'PENDING' and next_check_at is not null", Integer.class)).isEqualTo(5);

		orchestrator.redispatchOverdueSteps();
		assertThat(countDetail("DISPATCHED")).isEqualTo(10);

		for (int i = 0; i < 3; i++) {
			orchestrator.receiveResult(success("C" + i, DETAIL_COLLECTION, 1));
		}
		orchestrator.redispatchOverdueSteps();
		assertThat(countDetail("DISPATCHED")).isEqualTo(10);
		assertThat(countDetail("COMPLETED")).isEqualTo(3);
		assertThat(countDetail("PENDING")).isEqualTo(2);
	}

	private int countDetail(String status) {
		return jdbc.queryForObject("select count(*) from ingestion_step where step_type = 'DETAIL_COLLECTION' and status = ?",
				Integer.class, status);
	}

	private void completeUpToNormalize(String externalId) {
		collect.register(listed(externalId));
		orchestrator.receiveResult(success(externalId, DETAIL_COLLECTION, 1));
		orchestrator.receiveResult(success(externalId, GENRE_CLASSIFICATION, 1));
		orchestrator.receiveResult(success(externalId, HOURS_COLLECTION, 1));
		assertThat(status(jdbc, externalId, NORMALIZATION)).isEqualTo("DISPATCHED");
	}

	private static StepResult success(String externalId, StepType step, int attemptNo) {
		return new StepResult(externalId, step, attemptNo, null);
	}

	private static StepResult failure(String externalId, StepType step, int attemptNo, boolean retryable, String error) {
		return new StepResult(externalId, step, attemptNo,
				retryable ? StepFailure.retryable(error) : StepFailure.permanent(error));
	}
}
