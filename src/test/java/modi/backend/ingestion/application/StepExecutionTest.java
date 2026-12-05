package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.outbox;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepMessageMapper;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.support.FakeExternalApis.Detail;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.PayloadCodec;
import modi.backend.ingestion.messaging.StreamName;

class StepExecutionTest extends IngestionIntegrationTest {

	@Autowired
	StepExecutionFacade execution;

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestration;

	@Autowired
	SnapshotRepository snapshots;

	@Autowired
	DataSource dataSource;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	PayloadCodec codec;

	@Test
	void sameMessageTwice_callsExternalApiOnce_andReportsOnce() {
		// 사전 체크: 릴레이 재발행이나 넘겨받기로 같은 메시지가 다시 오면 외부 API도 결과 보고도 다시 하지 않는다.
		collect.register(listed("A1"));
		StepCommand command = command("A1", DETAIL_COLLECTION, 1);

		assertThat(execution.execute("m-1", command)).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		assertThat(execution.execute("m-1", command)).isEqualTo(StepExecutionFacade.Outcome.ALREADY_PROCESSED);

		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(results("A1")).singleElement().satisfies(fields -> assertThat(fields).containsEntry("success", "true"));
	}

	@Test
	void sameFailedMessageAgain_doesNotCallExternalApi() {
		// 실패를 보고한 메시지도 처리한 메시지다. 다시 하는 것은 오케스트레이터의 재지시(새 메시지 ID)가 맡는다.
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.RETRYABLE);
		StepCommand command = command("A1", DETAIL_COLLECTION, 1);

		assertThat(execution.execute("m-1", command)).isEqualTo(StepExecutionFacade.Outcome.FAILED);
		assertThat(execution.execute("m-1", command)).isEqualTo(StepExecutionFacade.Outcome.ALREADY_PROCESSED);

		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(results("A1")).singleElement().satisfies(fields -> assertThat(fields).containsEntry("success", "false"));
	}

	@Test
	void redispatchedCommand_callsExternalApiAgain_andSnapshotTakesThatAttempt() {
		// 재지시는 확인하지 않고 다시 지시한 것이라(새 메시지 ID) 외부 API를 다시 부른다. 결과는 오케스트레이터가 한 번만 반영한다.
		runEnrichment(listed("A1"));

		assertThat(execute(command("A1", GENRE_CLASSIFICATION, 2))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(faults.callsOf("A1", GENRE_CLASSIFICATION)).isEqualTo(2);
		assertThat(results("A1").getLast()).containsEntry("success", "true").containsEntry("attemptNo", "2");
		assertThat(jdbc.queryForObject("select attempt_no from genre_snapshot", Integer.class)).isEqualTo(2);
	}

	@Test
	void lateSuccessOfEarlierAttempt_doesNotOverwriteSnapshot() {
		// 메시지 버저닝: 재지시 뒤에 이전 시도의 결과가 늦게 와도 저장된 시도 번호보다 작으면 반영하지 않는다.
		collect.register(listed("A1"));
		assertThat(execute(command("A1", DETAIL_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		faults.answerGenre("A1", "사진");
		assertThat(execute(command("A1", GENRE_CLASSIFICATION, 2))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		faults.answerGenre("A1", "회화");

		assertThat(execute(command("A1", GENRE_CLASSIFICATION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(snapshots.findGenre("A1").orElseThrow()).satisfies(genre -> {
			assertThat(genre.getGenreKeyword()).isEqualTo("사진");
			assertThat(genre.getAttemptNo()).isEqualTo(2);
		});
	}

	@Test
	void sameMessageAtTwoWorkers_passPreCheckTogether_isReflectedOnce() throws Exception {
		collect.register(listed("A1"));
		// 사후 체크: 같은 메시지를 받은 두 워커가 사전 체크를 함께 통과한 뒤 외부 API를 부르는 상황. 둘 다 들어올 때까지 호출을 붙든다.
		CyclicBarrier bothPassedCheck = new CyclicBarrier(2);
		faults.beforeCall("A1", DETAIL_COLLECTION, () -> await(bothPassedCheck));
		StepCommand command = command("A1", DETAIL_COLLECTION, 1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		List<Future<StepExecutionFacade.Outcome>> outcomes = new ArrayList<>();
		for (int worker = 0; worker < 2; worker++) {
			outcomes.add(pool.submit(() -> execution.execute("m-1", command)));
		}
		List<StepExecutionFacade.Outcome> finished = new ArrayList<>();
		for (Future<StepExecutionFacade.Outcome> outcome : outcomes) {
			finished.add(outcome.get());
		}
		pool.shutdown();

		assertThat(finished).containsExactlyInAnyOrder(StepExecutionFacade.Outcome.COMPLETED,
				StepExecutionFacade.Outcome.ALREADY_PROCESSED);
		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isEqualTo(2);
		assertThat(jdbc.queryForObject("select count(*) from culture_detail_snapshot", Integer.class)).isEqualTo(1);
		assertThat(jdbc.queryForObject("select count(*) from processed_message", Integer.class)).isEqualTo(1);
		assertThat(results("A1")).hasSize(1);
		results("A1").forEach(fields -> orchestration.receiveResult(StepMessageMapper.result(fields)));
		assertThat(outbox(jdbc, codec, IngestionQueues.commandOf(GENRE_CLASSIFICATION), "A1")).hasSize(1);
	}

	@Test
	void snapshotKeepsLatestAttempt_andDoesNotSwallowTooLongValue() {
		collect.register(listed("A1"));
		snapshots.saveDetail("A1", 1, Detail.withPrice("A1", "첫 값"));
		snapshots.saveDetail("A1", 3, Detail.withPrice("A1", "셋째 값"));
		snapshots.saveDetail("A1", 2, Detail.withPrice("A1", "늦은 둘째 값"));
		snapshots.saveDetail("A1", 3, Detail.withPrice("A1", "같은 시도의 다른 값"));

		assertThat(snapshots.findDetail("A1").orElseThrow()).satisfies(detail -> {
			assertThat(detail.getPrice()).isEqualTo("셋째 값");
			assertThat(detail.getAttemptNo()).isEqualTo(3);
		});
		assertThatThrownBy(() -> snapshots.saveDetail("A2", 1, Detail.withPhone("A2", "가".repeat(101))))
				.isInstanceOf(DataAccessException.class);
	}

	@Test
	void unsavableAnswer_isReportedWithItsReason() {
		// 열에 들어가지 않는 값은 다시 받아도 저장할 수 없다. 보고하지 않으면 재전달과 재지시마다 외부 API를 다시 부르고 사유가 TIMEOUT으로 남는다.
		collect.register(listed("A1"));
		execute(command("A1", DETAIL_COLLECTION, 1));
		faults.answerGenre("A1", "가".repeat(51));

		assertThat(execute(command("A1", GENRE_CLASSIFICATION, 1)))
				.isEqualTo(StepExecutionFacade.Outcome.FAILED);

		assertThat(results("A1").getLast()).containsEntry("success", "false").containsEntry("retryable", "false");
		assertThat(results("A1").getLast().get("error")).startsWith("SNAPSHOT_UNSAVABLE: ").contains("genre_keyword");
		assertThat(jdbc.queryForObject("select count(*) from genre_snapshot", Integer.class)).isZero();
	}

	@Test
	void externalCall_holdsNoConnection() throws Exception {
		// 트랜잭션이 없어도 커넥션을 쥘 수 있다. 외부 API를 부르는 순간 풀에서 빌려 간 커넥션이 없어야 한다.
		collect.register(listed("A1"));
		HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
		List<Integer> activeDuringCall = new ArrayList<>();
		for (StepType stepType : List.of(DETAIL_COLLECTION, GENRE_CLASSIFICATION)) {
			faults.beforeCall("A1", stepType, () -> activeDuringCall.add(pool.getActiveConnections()));
			execute(command("A1", stepType, 1));
		}

		assertThat(activeDuringCall).containsExactly(0, 0);
	}

	@Test
	void externalApiCall_isRecordedBeforeRequest_andUpdatedWithResult() {
		// 워커가 결과를 보고하기 전에 죽어도 요청한 사실이 남게, 요청 기록을 호출 전에 커밋하고 결과를 받으면 갱신한다.
		collect.register(listed("A1"));
		List<Map<String, Object>> seenDuringCall = new ArrayList<>();
		faults.beforeCall("A1", DETAIL_COLLECTION, () -> seenDuringCall.addAll(
				jdbc.queryForList("select message_id, api, result from external_api_request")));
		faults.fail("A1", GENRE_CLASSIFICATION, 1, FakeExternalApis.Kind.RETRYABLE);

		execution.execute("m-detail", command("A1", DETAIL_COLLECTION, 1));
		execution.execute("m-genre", command("A1", GENRE_CLASSIFICATION, 1));
		execution.execute("m-normalize", command("A1", NORMALIZATION, 1));

		assertThat(seenDuringCall).singleElement().satisfies(row -> assertThat(row)
				.containsEntry("message_id", "m-detail").containsEntry("api", "detail").containsEntry("result", null));
		List<Map<String, Object>> calls = jdbc.queryForList(
				"select message_id, api, attempt_no, result, reason, responded_at from external_api_request order by id");
		assertThat(calls).as("정규화는 외부 API를 부르지 않는다").hasSize(2);
		assertThat(calls.get(0)).containsEntry("message_id", "m-detail").containsEntry("attempt_no", 1)
				.containsEntry("result", "SUCCEEDED").containsEntry("reason", null);
		assertThat(calls.get(0).get("responded_at")).isNotNull();
		assertThat(calls.get(1)).containsEntry("message_id", "m-genre").containsEntry("api", "genre")
				.containsEntry("result", "FAILED");
		assertThat((String) calls.get(1).get("reason")).contains("planned RETRYABLE fault");
	}

	@Test
	void crashBeforeResult_leavesRequestWithoutResult() {
		// 결과 기록이 없는 요청은 결과를 알 수 없는 요청이다. 다시 실행은 단계의 응답 시간 초과 재지시가 맡는다.
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.CRASH);

		assertThatThrownBy(() -> execute(command("A1", DETAIL_COLLECTION, 1))).isInstanceOf(IllegalStateException.class);

		assertThat(results("A1")).as("보고하지 않는다").isEmpty();
		assertThat(jdbc.queryForList("select result, responded_at from external_api_request")).singleElement()
				.satisfies(row -> assertThat(row).containsEntry("result", null).containsEntry("responded_at", null));
	}

	@Test
	void execute_insideTransaction_isRejected() {
		collect.register(listed("A1"));

		assertThatThrownBy(() -> tx.executeWithoutResult(status -> execute(command("A1", DETAIL_COLLECTION, 1))))
				.isInstanceOf(IllegalTransactionStateException.class);
		assertThatThrownBy(() -> tx.executeWithoutResult(status -> collect.collect()))
				.isInstanceOf(IllegalTransactionStateException.class);
		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isZero();
	}

	@Test
	void expiredCommand_isSkipped_withoutExternalCallOrReport() {
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		StepCommand command = command("A1", DETAIL_COLLECTION, 1);
		clock.advance(Duration.ofMinutes(5));

		assertThat(execute(command)).isEqualTo(StepExecutionFacade.Outcome.EXPIRED);

		assertThat(results("A1")).isEmpty();
		// 결함이 소비되지 않았다 = 외부 API를 부르지 않았다.
		assertThat(execute(command("A1", DETAIL_COLLECTION, 2))).isEqualTo(StepExecutionFacade.Outcome.FAILED);
	}

	@Test
	void commandAtItsDeadline_isExpired() {
		// 오케스트레이터는 기한과 같은 시각에 이미 다시 지시한다(next_check_at <= now). 그 시각에 넘겨받은 이전 커맨드는 실행하지 않는다.
		collect.register(listed("A1"));
		StepCommand command = command("A1", DETAIL_COLLECTION, 1);
		clock.advance(Duration.ofSeconds(30));

		assertThat(execute(command)).isEqualTo(StepExecutionFacade.Outcome.EXPIRED);

		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isZero();
	}

	@Test
	void externalFailures_areReportedWithRetryability_andCrashIsNotReported() {
		collect.register(listed("A1"));
		collect.register(listed("A2"));
		collect.register(listed("A3"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.RETRYABLE);
		faults.fail("A2", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);
		faults.fail("A3", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.CRASH);

		assertThat(execute(command("A1", DETAIL_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.FAILED);
		assertThat(execute(command("A2", DETAIL_COLLECTION, 1))).isEqualTo(StepExecutionFacade.Outcome.FAILED);
		assertThatThrownBy(() -> execute(command("A3", DETAIL_COLLECTION, 1))).isInstanceOf(IllegalStateException.class);

		assertThat(results("A1")).singleElement().satisfies(fields -> assertThat(fields)
				.containsEntry("success", "false").containsEntry("retryable", "true"));
		assertThat(results("A2")).singleElement().satisfies(fields -> assertThat(fields)
				.containsEntry("success", "false").containsEntry("retryable", "false"));
		assertThat(results("A3")).isEmpty();
		assertThat(jdbc.queryForObject("select count(*) from culture_detail_snapshot", Integer.class)).isZero();
	}

	@Test
	void normalize_registersCoreRows_once() {
		runEnrichment(listed("A1"));

		assertThat(execute(command("A1", NORMALIZATION, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		assertThat(execute(command("A1", NORMALIZATION, 2))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(jdbc.queryForObject("select count(*) from exhibitions where external_id = 'A1'", Integer.class))
				.isEqualTo(1);
		assertThat(jdbc.queryForObject("select count(*) from exhibition_place where name = '전시장 A1'", Integer.class))
				.isEqualTo(1);
		assertThat(jdbc.queryForObject("select count(*) from exhibition_detail d join exhibitions e on e.id = d.exhibition_id "
				+ "where e.external_id = 'A1'", Integer.class)).isEqualTo(1);
		Map<String, Object> exhibition = jdbc.queryForMap("select * from exhibitions where external_id = 'A1'");
		assertThat(exhibition.get("title")).isEqualTo("전시 A1");
		assertThat(exhibition.get("category")).isEqualTo("PAINTING");
		assertThat(jdbc.queryForObject("select genre_keyword from exhibition_genre g join exhibitions e on e.id = g.exhibition_id "
				+ "where e.external_id = 'A1'", String.class)).isEqualTo(jdbc.queryForObject(
						"select genre_keyword from genre_snapshot where external_id = 'A1'", String.class));
	}

	@Test
	void normalize_rejectsBlankTitle_asNonRetryableFailure() {
		runEnrichment(listed("A1", " ", "전시장 A1"));

		assertThat(execute(command("A1", NORMALIZATION, 1))).isEqualTo(StepExecutionFacade.Outcome.FAILED);

		Map<String, String> last = results("A1").getLast();
		assertThat(last).containsEntry("success", "false").containsEntry("retryable", "false");
		assertThat(last.get("error")).contains("TITLE_BLANK");
		assertThat(jdbc.queryForObject("select count(*) from exhibitions where external_id = 'A1'", Integer.class)).isZero();
	}

	@Test
	void normalizeOfManyItemsAtSameNewVenueAtOnce_sharesOnePlaceRow_andConflictsAreRetried() throws Exception {
		int items = 6;
		for (int i = 0; i < items; i++) {
			runEnrichment(listed("V" + i, "공유 전시장"));
		}
		CyclicBarrier barrier = new CyclicBarrier(items);
		ExecutorService pool = Executors.newFixedThreadPool(items);
		List<Future<StepExecutionFacade.Outcome>> outcomes = new ArrayList<>();
		for (int i = 0; i < items; i++) {
			String externalId = "V" + i;
			outcomes.add(pool.submit(() -> {
				barrier.await();
				return execute(command(externalId, NORMALIZATION, 1));
			}));
		}
		// 코어의 resolve-or-create는 먼저 찾고 없으면 만든다. 같은 새 전시장을 동시에 만들면 하나만 남고 나머지는 UNIQUE에 걸린다.
		// 걸린 건은 다시 하면 나을 수 있는 실패로 보고하고, 다음 시도는 이미 있는 전시장을 찾아 등록한다.
		List<String> conflicted = new ArrayList<>();
		for (int i = 0; i < items; i++) {
			StepExecutionFacade.Outcome outcome = outcomes.get(i).get();
			if (outcome == StepExecutionFacade.Outcome.FAILED) {
				conflicted.add("V" + i);
			} else {
				assertThat(outcome).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
			}
		}
		pool.shutdown();
		for (String externalId : conflicted) {
			assertThat(results(externalId).getLast()).containsEntry("retryable", "true");
			assertThat(results(externalId).getLast().get("error")).startsWith("REGISTRATION_CONFLICT: ");
			assertThat(execute(command(externalId, NORMALIZATION, 2))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		}

		assertThat(jdbc.queryForObject("select count(*) from exhibition_place where name = '공유 전시장'", Integer.class))
				.isEqualTo(1);
		String ids = java.util.stream.IntStream.range(0, items).mapToObj(i -> "'V" + i + "'")
				.collect(java.util.stream.Collectors.joining(", "));
		assertThat(jdbc.queryForObject("select count(*) from exhibitions where external_id in (" + ids + ")", Integer.class))
				.isEqualTo(items);
		assertThat(jdbc.queryForObject("select count(distinct exhibition_place_id) from exhibitions where external_id in ("
				+ ids + ")", Integer.class)).isEqualTo(1);
	}

	@Test
	void overflowLane_reachesGenreClassifier() {
		// 허가 게이트가 정한 차선이 커맨드 실행을 거쳐 장르 분류기까지 온다(대역은 OVERFLOW면 OpenAI가 답한 것으로 남긴다)
		collect.register(listed("A1"));
		execute(command("A1", DETAIL_COLLECTION, 1));

		assertThat(execution.execute(UUID.randomUUID().toString(), command("A1", GENRE_CLASSIFICATION, 1), Lane.OVERFLOW))
				.isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(jdbc.queryForObject("select genre_provider from genre_snapshot", String.class)).isEqualTo("OPENAI");
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private void runEnrichment(CatalogExhibitionData entry) {
		collect.register(entry);
		for (StepType step : List.of(DETAIL_COLLECTION, GENRE_CLASSIFICATION)) {
			assertThat(execute(command(entry.externalId(), step, 1))).isEqualTo(StepExecutionFacade.Outcome.COMPLETED);
		}
	}

	/** 오케스트레이터가 발행한 새 메시지 하나(메시지 ID는 발행마다 새로 생긴다). */
	private StepExecutionFacade.Outcome execute(StepCommand command) {
		return execution.execute(UUID.randomUUID().toString(), command);
	}

	private StepCommand command(String externalId, StepType step, int attemptNo) {
		return new StepCommand(externalId, step, attemptNo, clock.localNow().plusSeconds(30));
	}

	private List<Map<String, String>> results(String externalId) {
		return outbox(jdbc, codec, IngestionQueues.RESULTS, externalId);
	}
}
