package modi.backend.ingestion;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.attemptNo;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static modi.backend.ingestion.support.IngestionFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;

import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.interfaces.delivery.StepCommandConsumer;
import modi.backend.ingestion.interfaces.delivery.StepResultConsumer;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.OutboxRelay;
import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/** 수집부터 알림까지 스트림을 실제로 거치는 장애 시나리오. */
class IngestionEndToEndTest extends IngestionIntegrationTest {

	/** 장르 단계의 응답 기한(app.ingestion.steps.genre-classification.timeout). */
	private static final Duration GENRE_TIMEOUT = Duration.ofSeconds(140);

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestrator;

	@Autowired
	IngestionDriver driver;

	@Autowired
	OutboxRelay relay;

	@Autowired
	StepCommandConsumer commandConsumer;

	@Autowired
	StepResultConsumer resultConsumer;

	@Autowired
	StreamReader reader;


	@Test
	void fullCatalog_withTwoInstances_completesEveryValidItemExactlyOnce() throws Exception {
		// 60건, 전시장 10곳을 나눠 쓴다. 10건에 하나는 장소 이름이 없어 등록 조건을 만족하지 않는다.
		List<CatalogExhibitionData> catalog = IntStream.range(0, 60)
				.mapToObj(i -> listed("E" + i, i % 10 == 9 ? " " : "공유 전시장 " + (i % 10)))
				.toList();
		long rejectable = catalog.stream().filter(item -> item.place().isBlank()).count();
		long valid = catalog.size() - rejectable;
		faults.answerCatalog(catalog);

		assertThat(collect.collect().created()).isEqualTo(catalog.size());
		ExecutorService pool = Executors.newFixedThreadPool(2);
		Future<Integer> first = pool.submit(() -> driver("app1").runUntilQuiet());
		Future<Integer> second = pool.submit(() -> driver("app2").runUntilQuiet());
		first.get();
		second.get();
		pool.shutdown();
		// 같은 새 전시장을 두 서버가 동시에 만들면 하나는 UNIQUE에 걸려 재시도를 기다린다. 백오프가 지나면 마저 등록한다.
		for (int round = 0; round < 10 && count("select count(*) from ingestion_step where status = 'RETRY_WAITING'") > 0;
				round++) {
			clock.advance(Duration.ofMinutes(11));
			driver("app1").runUntilQuiet();
		}

		assertThat(count("select count(*) from ingestion_step where step_type = 'NORMALIZATION' and status = 'COMPLETED'"))
				.isEqualTo(valid);
		assertThat(count("select count(*) from ingestion_step where status = 'HALTED'")).isEqualTo(rejectable);
		assertThat(count("select count(*) from ingestion_step where status = 'HALTED' and step_type <> 'NORMALIZATION'")).isZero();
		assertThat(count("select count(*) from ingestion_step where status not in ('COMPLETED', 'HALTED')")).isZero();
		assertThat(count("select max(attempt_no) from ingestion_step where step_type <> 'NORMALIZATION'"))
				.as("외부 API 단계는 장애 없이 재지시 없음").isEqualTo(1);
		assertThat(count("select count(*) from exhibitions e join culture_list_snapshot l on l.external_id = e.external_id"))
				.isEqualTo(valid);
		assertThat(count("select count(*) from exhibition_place where name like '공유 전시장 %'")).isEqualTo(9);
		assertThat(count("select count(*) from processed_message")).as("메시지마다 한 번 반영").isEqualTo(
				count("select count(*) from outbox where stream = 'collect.step-results'"));
		awaitAlerts();
		assertThat(slack.sent()).filteredOn(text -> text.startsWith("새 전시")).hasSize((int) valid);
	}

	@Test
	void workerCrash_isRecoveredByTimeout_andStaleCommandIsNotExecutedAgain() {
		collect.register(listed("A1"));
		faults.fail("A1", GENRE_CLASSIFICATION, 1, FakeExternalApis.Kind.CRASH);

		driver("app").runUntilQuiet();
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("DISPATCHED");
		assertThat(reader.pendingCount(IngestionQueues.commandOf(StepType.GENRE_CLASSIFICATION), IngestionQueues.WORKERS)).isEqualTo(1);

		clock.advance(GENRE_TIMEOUT);
		driver("app").runUntilQuiet();
		commandConsumer.reclaimOnce(IngestionQueues.commandOf(StepType.GENRE_CLASSIFICATION), "other", Duration.ZERO);

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(attemptNo(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo(2);
		// 결과를 알 수 없던 요청(1번째 시도)은 기록에 그대로 남고, 응답 시간 초과 재지시(2번째 시도)가 다시 실행했다.
		assertThat(jdbc.queryForList("select attempt_no, result from external_api_request where api = 'genre' order by id"))
				.extracting(row -> row.get("attempt_no"), row -> row.get("result"))
				.containsExactly(tuple(1, null), tuple(2, "SUCCEEDED"));
		assertThat(reader.pendingCount(IngestionQueues.commandOf(StepType.GENRE_CLASSIFICATION), IngestionQueues.WORKERS)).isZero();
		awaitAlerts();
		assertThat(slack.sent()).hasSize(1);
	}

	@Test
	void retryableFailureTwice_thenSucceedsAfterBackoff() {
		collect.register(listed("A1"));
		faults.fail("A1", GENRE_CLASSIFICATION, 2, FakeExternalApis.Kind.RETRYABLE);

		driver("app").runUntilQuiet();
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("RETRY_WAITING");
		clock.advance(Duration.ofSeconds(5));
		driver("app").runUntilQuiet();
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("RETRY_WAITING");
		clock.advance(Duration.ofSeconds(10));
		driver("app").runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(step(jdbc, "A1", GENRE_CLASSIFICATION).get("attempt_count")).isEqualTo(3);
	}

	@Test
	void duplicatedRecords_areAbsorbed() {
		collect.register(listed("A1"));
		driver("app").runUntilQuiet();
		awaitAlerts();
		assertThat(slack.sent()).hasSize(1);

		// 릴레이가 XADD 뒤 SENT 표시 전에 죽은 것처럼, 이미 나간 레코드를 같은 내용으로 한 번 더 넣는다.
		for (StreamName stream : List.of(IngestionQueues.commandOf(StepType.DETAIL_COLLECTION),
				IngestionQueues.commandOf(StepType.NORMALIZATION), IngestionQueues.RESULTS)) {
			duplicateRecords(stream);
		}
		driver("app").runUntilQuiet();

		assertThat(count("select count(*) from culture_detail_snapshot")).isEqualTo(1);
		assertThat(count("select count(*) from exhibitions where external_id = 'A1'")).isEqualTo(1);
		// 다시 넣은 레코드는 메시지 ID(outbox event_id)가 같아 워커의 사전 체크에서 끝난다: 외부 API도 결과 보고도 다시 없다.
		assertThat(faults.callsOf("A1", StepType.DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(count("select count(*) from outbox where stream = 'collect.step-results'")).isEqualTo(4);
		awaitAlerts();
		assertThat(slack.sent()).hasSize(1);
		assertThat(attemptNo(jdbc, "A1", NORMALIZATION)).isEqualTo(1);
	}

	@Test
	void resultLeftUnackedByCrashedOrchestrator_isReclaimed() {
		collect.register(listed("A1"));
		relay.relay(100);
		commandConsumer.pollOnce(IngestionQueues.commandOf(StepType.DETAIL_COLLECTION), "w", null);
		relay.relay(100);
		// 결과를 읽은 오케스트레이터가 처리 전에 죽었다: 읽기만 하고 확인하지 않는다.
		assertThat(reader.read(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR, "crashed", 10, null)).hasSize(1);

		driver("app").runUntilQuiet();
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");

		assertThat(resultConsumer.reclaimOnce("alive", Duration.ZERO)).isEqualTo(1);
		driver("app").runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(reader.pendingCount(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR)).isZero();
	}

	@Test
	void redisLosingConsumerGroups_isRepairedWithoutRestart() {
		collect.register(listed("A1"));
		// Redis가 데이터 없이 재시작된 상황: 스트림과 컨슈머 그룹이 모두 사라진다. outbox 행은 DB에 남아 있다.
		// (Redis는 스위트가 공유해 이 경로의 키만 지운다.)
		deleteStreams();

		driver("app").runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		awaitAlerts();
		assertThat(slack.sent()).hasSize(1);
	}

	private IngestionDriver driver(String prefix) {
		return driver.named(prefix);
	}

	private long count(String sql) {
		Number value = jdbc.queryForObject(sql, Number.class);
		return value == null ? 0 : value.longValue();
	}

}
