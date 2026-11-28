package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.attemptNo;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.outbox;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static modi.backend.ingestion.support.IngestionFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.interfaces.admin.AdminSession;
import modi.backend.ingestion.messaging.PayloadCodec;

/** 다시 시도해도 풀리지 않는 실패(글 문제 5): 중단, DLQ, 수동 재처리. */
class DeadLetterTest extends IngestionIntegrationTest {

	/** 상세 단계의 응답 기한(app.ingestion.steps.detail-collection.timeout). */
	private static final Duration DETAIL_TIMEOUT = Duration.ofSeconds(305);

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestration;

	@Autowired
	DeadLetterFacade deadLetters;

	@Autowired
	IngestionDriver driver;

	@Autowired
	PayloadCodec codec;

	@Autowired
	WebApplicationContext context;

	@Autowired
	AdminSession adminSession;

	@Test
	void attemptsExhausted_goesToDlqWithReason() {
		collect.register(listed("A1"));
		for (int i = 0; i < 4; i++) {
			clock.advance(DETAIL_TIMEOUT);
			orchestration.redispatchOverdueSteps();
		}

		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("HALTED");
		assertThat(outbox(jdbc, codec, IngestionQueues.DEAD_LETTERS, "A1")).singleElement().satisfies(fields -> assertThat(fields)
				.containsEntry("sourceQueue", "collect.cmd.detail")
				.containsEntry("externalId", "A1")
				.containsEntry("stepType", "DETAIL_COLLECTION")
				.containsEntry("reason", "TIMEOUT"));

		driver.runUntilQuiet();

		Map<String, Object> row = jdbc.queryForMap("select * from dead_letter");
		assertThat(row).containsEntry("kind", "STEP").containsEntry("status", "OPEN").containsEntry("reason", "TIMEOUT")
				.containsEntry("source_queue", "collect.cmd.detail").containsEntry("external_id", "A1");
	}

	@Test
	void permanentFailure_goesToDlqOnFirstAttempt() {
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);

		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("HALTED");
		assertThat(step(jdbc, "A1", DETAIL_COLLECTION).get("attempt_count")).isEqualTo(1);
		assertThat(openDeadLetters()).hasSize(1);
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("PENDING");
	}

	@Test
	void reprocess_resetsAttemptCount_andResumesFromThatStep() throws Exception {
		collect.register(listed("A1"));
		faults.fail("A1", GENRE_CLASSIFICATION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		driver.runUntilQuiet();
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("HALTED");
		long id = openDeadLetters().getFirst();

		MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
		String session = adminSession.issue("admin@yeowun.test");
		mvc.perform(get("/api-admin/v1/ingestion/dead-letters?status=OPEN&page=0&size=20")
						.header("X-Admin-Session", session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data[0].id").value(id))
				.andExpect(jsonPath("$.data[0].stepType").value("GENRE_CLASSIFICATION"));
		mvc.perform(post("/api-admin/v1/ingestion/dead-letters/" + id + "/reprocess")
						.header("X-Admin-Session", session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.outcome").value("RESUMED"));

		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("DISPATCHED");
		assertThat(step(jdbc, "A1", GENRE_CLASSIFICATION).get("attempt_count")).isEqualTo(1);
		assertThat(attemptNo(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo(2);
		driver.runUntilQuiet();
		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(openDeadLetters()).isEmpty();
	}

	@Test
	void reprocessTwiceAtOnce_dispatchesOnce() throws Exception {
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		driver.runUntilQuiet();
		long id = openDeadLetters().getFirst();

		CyclicBarrier barrier = new CyclicBarrier(2);
		ExecutorService admins = Executors.newFixedThreadPool(2);
		List<Future<DeadLetterFacade.ReprocessOutcome>> outcomes = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			outcomes.add(admins.submit(() -> {
				barrier.await();
				return deadLetters.reprocess(id);
			}));
		}
		List<DeadLetterFacade.ReprocessOutcome> results = List.of(outcomes.get(0).get(), outcomes.get(1).get());
		admins.shutdown();

		assertThat(results).containsExactlyInAnyOrder(DeadLetterFacade.ReprocessOutcome.RESUMED,
				DeadLetterFacade.ReprocessOutcome.ALREADY_REPROCESSED);
		assertThat(attemptNo(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo(2);
	}

	@Test
	void reprocessAfterLateSuccess_closesWithoutDispatch() {
		collect.register(listed("A1"));
		orchestration.receiveResult(new StepResult("A1", DETAIL_COLLECTION, 1, StepFailure.permanent("400")));
		driver.runUntilQuiet();
		long id = openDeadLetters().getFirst();
		orchestration.receiveResult(new StepResult("A1", DETAIL_COLLECTION, 1, null));
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("COMPLETED");

		assertThat(deadLetters.reprocess(id)).isEqualTo(DeadLetterFacade.ReprocessOutcome.CLOSED);

		assertThat(attemptNo(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(openDeadLetters()).isEmpty();
	}

	@Test
	void reprocessUnknownId_isNotFound() throws Exception {
		MockMvcBuilders.webAppContextSetup(context).build()
				.perform(post("/api-admin/v1/ingestion/dead-letters/999/reprocess")
						.header("X-Admin-Session", adminSession.issue("admin@yeowun.test")))
				.andExpect(status().isNotFound());
	}

	@Test
	void adminApi_withoutSession_isRejected() throws Exception {
		MockMvcBuilders.webAppContextSetup(context).build()
				.perform(get("/api-admin/v1/ingestion/dead-letters")).andExpect(status().isUnauthorized());
	}

	@Test
	void sameDeadLetterDeliveredTwice_isStoredOnce() {
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		driver.runUntilQuiet();

		duplicateRecords(IngestionQueues.DEAD_LETTERS);
		driver.runUntilQuiet();

		assertThat(openDeadLetters()).hasSize(1);
	}

	private List<Long> openDeadLetters() {
		return jdbc.queryForList("select id from dead_letter where status = 'OPEN' order by id", Long.class);
	}
}
