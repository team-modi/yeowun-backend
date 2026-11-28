package modi.backend.ingestion.interfaces.admin;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.interfaces.admin.AdminSession;

/**
 * 수집 관리 API가 관리 화면(admin.html 수집 탭)이 읽는 모양으로 응답한다: 진행 현황, 실행 기록, 상태별 단계, 수동 목록 수집.
 * 전시 한 건의 단계와 이력은 {@code StepHistoryTest}, 처리 불가 메시지와 재처리는 {@code DeadLetterTest}가 본다.
 */
class AdminIngestionV1ControllerTest extends IngestionIntegrationTest {

	@Autowired
	CollectFacade collect;

	@Autowired
	IngestionDriver driver;

	@Autowired
	WebApplicationContext context;

	@Autowired
	AdminSession adminSession;

	@Test
	void summary_countsStepsByStatus_andOpenDeadLetters() throws Exception {
		collect.register(listed("A1"));
		collect.register(listed("B1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		faults.fail("B1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.RETRYABLE);
		driver.runUntilQuiet();

		mvc().perform(admin(get("/api-admin/v1/ingestion/summary")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.openDeadLetters").value(1))
				.andExpect(jsonPath("$.data.steps[?(@.stepType == 'DETAIL_COLLECTION' && @.status == 'HALTED')].count")
						.value(contains(1)))
				.andExpect(jsonPath("$.data.steps[?(@.stepType == 'DETAIL_COLLECTION' && @.status == 'RETRY_WAITING')].count")
						.value(contains(1)))
				.andExpect(jsonPath("$.data.steps[?(@.stepType == 'NORMALIZATION' && @.status == 'PENDING')].count")
						.value(contains(2)));
	}

	@Test
	void runs_showTodaysCollectRun() throws Exception {
		faults.answerCatalog(List.of(listed("A1"), listed("B1")));
		collect.collectIfDue();

		mvc().perform(admin(get("/api-admin/v1/ingestion/runs?page=0&size=10")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.length()").value(1))
				.andExpect(jsonPath("$.data[0].runDate").value(clock.localNow().toLocalDate().toString()))
				.andExpect(jsonPath("$.data[0].status").value("COMPLETED"))
				.andExpect(jsonPath("$.data[0].attemptCount").value(1))
				.andExpect(jsonPath("$.data[0].fetched").value(2))
				.andExpect(jsonPath("$.data[0].created").value(2))
				.andExpect(jsonPath("$.data[0].startedAt").exists())
				.andExpect(jsonPath("$.data[0].finishedAt").exists());
	}

	@Test
	void steps_listByStatus_withPageAndSize() throws Exception {
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		driver.runUntilQuiet();

		mvc().perform(admin(get("/api-admin/v1/ingestion/steps?status=HALTED&page=0&size=20")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.length()").value(1))
				.andExpect(jsonPath("$.data[0].externalId").value("A1"))
				.andExpect(jsonPath("$.data[0].stepType").value("DETAIL_COLLECTION"))
				.andExpect(jsonPath("$.data[0].status").value("HALTED"))
				.andExpect(jsonPath("$.data[0].attemptCount").value(1))
				.andExpect(jsonPath("$.data[0].attemptNo").value(1))
				.andExpect(jsonPath("$.data[0].lastError").exists())
				.andExpect(jsonPath("$.data[0].updatedAt").exists());
		mvc().perform(admin(get("/api-admin/v1/ingestion/steps?status=HALTED&page=1&size=20")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data").value(empty()));
		mvc().perform(admin(get("/api-admin/v1/ingestion/steps?status=NOPE")))
				.andExpect(status().isBadRequest());
	}

	@Test
	void collect_startsNewExhibitionsNow() throws Exception {
		faults.answerCatalog(List.of(listed("A1"), listed("B1")));

		mvc().perform(admin(post("/api-admin/v1/ingestion/collect")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.fetched").value(2))
				.andExpect(jsonPath("$.data.created").value(2))
				.andExpect(jsonPath("$.data.rejected").value(empty()));
	}

	@Test
	void exhibitionNeverCollected_isNotFound() throws Exception {
		mvc().perform(admin(get("/api-admin/v1/ingestion/exhibitions/NEVER")))
				.andExpect(status().isNotFound());
	}

	private MockMvc mvc() {
		return MockMvcBuilders.webAppContextSetup(context).build();
	}

	private MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
		return request.header("X-Admin-Session", adminSession.issue("admin@yeowun.test"));
	}
}
