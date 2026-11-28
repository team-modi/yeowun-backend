package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.interfaces.admin.AdminSession;

/** 어느 단계의 상태가 언제 왜 바뀌었는지(글 목표 2). */
class StepHistoryTest extends IngestionIntegrationTest {

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestration;

	@Autowired
	WebApplicationContext context;

	@Autowired
	AdminSession adminSession;

	@Test
	void history_showsEveryTransitionWithTimeAndReason() {
		LocalDateTime startedAt = clock.localNow();
		collect.register(listed("A1"));
		success(DETAIL_COLLECTION, 1);
		clock.advance(Duration.ofSeconds(140));
		orchestration.redispatchOverdueSteps();
		clock.advance(Duration.ofSeconds(10));
		orchestration.receiveResult(new StepResult("A1", GENRE_CLASSIFICATION, 2, StepFailure.retryable("503")));
		clock.advance(Duration.ofSeconds(10));
		orchestration.redispatchOverdueSteps();
		success(GENRE_CLASSIFICATION, 3);

		assertThat(history(GENRE_CLASSIFICATION)).containsExactly(
				"1 PENDING>DISPATCHED null 0",
				"2 DISPATCHED>DISPATCHED TIMEOUT 140",
				"2 DISPATCHED>RETRY_WAITING 503 150",
				"3 RETRY_WAITING>DISPATCHED null 160",
				"3 DISPATCHED>COMPLETED null 160");
		assertThat(jdbc.queryForObject("select min(occurred_at) from ingestion_step_history", LocalDateTime.class))
				.isEqualTo(startedAt);
	}

	@Test
	void halt_isRecordedWithReason() {
		collect.register(listed("A1"));
		orchestration.receiveResult(new StepResult("A1", DETAIL_COLLECTION, 1, StepFailure.permanent("404 gone")));

		assertThat(history(DETAIL_COLLECTION)).containsExactly(
				"1 PENDING>DISPATCHED null 0", "1 DISPATCHED>HALTED 404 gone 0");
	}

	@Test
	void ignoredResult_writesNoHistory() {
		collect.register(listed("A1"));
		success(DETAIL_COLLECTION, 1);
		int before = historyCount();

		success(DETAIL_COLLECTION, 1);
		orchestration.receiveResult(new StepResult("A1", GENRE_CLASSIFICATION, 9, StepFailure.permanent("old")));

		assertThat(historyCount()).isEqualTo(before);
	}

	@Test
	void adminApi_showsStepsAndHistoryTogether() throws Exception {
		collect.register(listed("A1"));
		orchestration.receiveResult(new StepResult("A1", DETAIL_COLLECTION, 1, StepFailure.permanent("404 gone")));

		MockMvcBuilders.webAppContextSetup(context).build()
				.perform(get("/api-admin/v1/ingestion/exhibitions/A1")
						.header("X-Admin-Session", adminSession.issue("admin@yeowun.test")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.steps.length()").value(4))
				.andExpect(jsonPath("$.data.history[1].stepType").value("DETAIL_COLLECTION"))
				.andExpect(jsonPath("$.data.history[1].toStatus").value("HALTED"))
				.andExpect(jsonPath("$.data.history[1].reason").value("404 gone"));
	}

	private void success(StepType stepType, int attemptNo) {
		orchestration.receiveResult(new StepResult("A1", stepType, attemptNo, null));
	}

	private int historyCount() {
		return jdbc.queryForObject("select count(*) from ingestion_step_history", Integer.class);
	}

	/** "시도번호 이전>이후 사유 시작부터 지난 초" */
	private List<String> history(StepType stepType) {
		LocalDateTime startedAt = jdbc.queryForObject("select min(occurred_at) from ingestion_step_history",
				LocalDateTime.class);
		return jdbc.query("select * from ingestion_step_history where step_type = ? order by id",
				(rs, row) -> "%d %s>%s %s %d".formatted(rs.getInt("attempt_no"), rs.getString("from_status"),
						rs.getString("to_status"), rs.getString("reason"),
						Duration.between(startedAt, rs.getObject("occurred_at", LocalDateTime.class)).toSeconds()),
				stepType.name());
	}
}
