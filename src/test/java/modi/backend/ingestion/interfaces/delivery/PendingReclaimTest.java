package modi.backend.ingestion.interfaces.delivery;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.attemptNo;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.outbox;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;

import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.StepExecutionFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepMessageMapper;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.PayloadCodec;
import modi.backend.ingestion.messaging.OutboxRelay;
import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamMessage;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/** 처리 중 종료된 메시지의 재전달과, 여러 번 전달해도 처리하지 못한 메시지의 격리(글 문제 5). */
class PendingReclaimTest extends IngestionIntegrationTest {

	/** 장르 단계의 응답 기한(app.ingestion.steps.genre-classification.timeout). */
	private static final Duration GENRE_TIMEOUT = Duration.ofSeconds(140);

	private static final StreamName DETAIL_QUEUE = IngestionQueues.commandOf(DETAIL_COLLECTION);
	private static final StreamName GENRE_QUEUE = IngestionQueues.commandOf(GENRE_CLASSIFICATION);

	@Autowired
	CollectFacade collect;

	@Autowired
	StepCommandConsumer commandConsumer;

	@Autowired
	StepResultConsumer resultConsumer;

	@Autowired
	StreamReader reader;

	@Autowired
	IngestionDriver driver;

	@Autowired
	OutboxRelay relay;

	@Autowired
	StepExecutionFacade execution;

	@Autowired
	PayloadCodec codec;

	@Test
	void workerDiesMidCommand_isRedeliveredBeforeTimeout() {
		collect.register(listed("A1"));
		faults.fail("A1", GENRE_CLASSIFICATION, 1, FakeExternalApis.Kind.CRASH);
		driver.runUntilQuiet();
		assertThat(status(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo("DISPATCHED");

		// 응답 기한이 지나기 전에 다른 컨슈머가 넘겨받는다. 시계는 그대로다.
		assertThat(commandConsumer.reclaimOnce(GENRE_QUEUE, "other", Duration.ZERO)).isEqualTo(1);
		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(attemptNo(jdbc, "A1", GENRE_CLASSIFICATION)).isEqualTo(1);
		assertThat(pending(GENRE_QUEUE, IngestionQueues.WORKERS)).isZero();
	}

	@Test
	void redeliveredCommandAfterDeadline_isNotExecuted() {
		collect.register(listed("A1"));
		faults.fail("A1", GENRE_CLASSIFICATION, 1, FakeExternalApis.Kind.CRASH);
		driver.runUntilQuiet();
		clock.advance(GENRE_TIMEOUT.plusSeconds(1));

		commandConsumer.reclaimOnce(GENRE_QUEUE, "other", Duration.ZERO);

		assertThat(faults.callsOf("A1", GENRE_CLASSIFICATION)).isEqualTo(1);
		assertThat(pending(GENRE_QUEUE, IngestionQueues.WORKERS)).isZero();
	}

	@Test
	void reclaimedAfterWorkerFinished_isAckedWithoutCallingOrReportingAgain() {
		// 워커가 스냅샷과 결과 보고까지 커밋하고 확인(XACK) 전에 죽었다. 넘겨받은 메시지는 메시지 ID가 그대로라 사전 체크에서 끝난다.
		collect.register(listed("A1"));
		relay.relay(100);
		List<StreamMessage> read = reader.read(DETAIL_QUEUE, IngestionQueues.WORKERS, "crashed", 10, null);
		assertThat(read).hasSize(1);
		StreamMessage message = read.getFirst();
		assertThat(execution.execute(message.eventId(), StepMessageMapper.command(message.fields())))
				.isEqualTo(StepExecutionFacade.Outcome.COMPLETED);

		assertThat(commandConsumer.reclaimOnce(DETAIL_QUEUE, "other", Duration.ZERO)).isEqualTo(1);

		assertThat(pending(DETAIL_QUEUE, IngestionQueues.WORKERS)).isZero();
		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isEqualTo(1);
		assertThat(outbox(jdbc, codec, IngestionQueues.RESULTS, "A1")).hasSize(1);
	}

	@Test
	void undecodableMessage_movesToDlqAfterThreeDeliveries() {
		addRaw(DETAIL_QUEUE, "A1", "not json");

		driver.runUntilQuiet();
		commandConsumer.reclaimOnce(DETAIL_QUEUE, "other", Duration.ZERO);
		commandConsumer.reclaimOnce(DETAIL_QUEUE, "other", Duration.ZERO);
		assertThat(pending(DETAIL_QUEUE, IngestionQueues.WORKERS)).as("순차 배포 중엔 새 버전이 해석할 수 있어 세 번까지 둔다").isEqualTo(1);

		commandConsumer.reclaimOnce(DETAIL_QUEUE, "other", Duration.ZERO);
		driver.runUntilQuiet();

		assertThat(pending(DETAIL_QUEUE, IngestionQueues.WORKERS)).isZero();
		Map<String, Object> row = jdbc.queryForMap("select * from dead_letter");
		assertThat(row).containsEntry("kind", "MESSAGE").containsEntry("source_queue", "collect.cmd.detail")
				.containsEntry("external_id", "A1").containsEntry("payload", "not json").containsEntry("status", "OPEN");
	}

	@Test
	void undecodableRecordInBatch_doesNotBlockOthers() {
		for (int i = 0; i < 5; i++) {
			collect.register(listed("A" + i));
		}
		addRaw(DETAIL_QUEUE, "X", "not json");
		addRaw(IngestionQueues.RESULTS, "X", "{broken");

		driver.runUntilQuiet();

		assertThat(jdbc.queryForObject("select count(*) from ingestion_step where step_type = 'NORMALIZATION' "
				+ "and status = 'COMPLETED'", Integer.class)).isEqualTo(5);
	}

	@Test
	void undecodableAtTheHead_doesNotBlockReclaimOfLaterOnes() {
		for (int i = 0; i < 12; i++) {
			addRaw(IngestionQueues.RESULTS, "X" + i, "{broken");
		}
		collect.register(listed("A1"));
		assertThat(resultConsumer.pollOnce("w", null)).isEqualTo(12);
		resultConsumer.reclaimOnce("other", Duration.ZERO);

		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
	}

	@Test
	void unknownStepType_doesNotLoopForever() {
		// 단계를 지우는 배포 뒤 남은 메시지. 명령 큐와 결과 큐 모두 끝이 있어야 한다.
		Map<String, String> command = Map.of("externalId", "A1", "stepType", "PLACE", "attemptNo", "1",
				"expiresAt", clock.localNow().plusSeconds(30).toString());
		Map<String, String> result = Map.of("externalId", "A1", "stepType", "PLACE", "attemptNo", "1", "success", "true");
		addRaw(DETAIL_QUEUE, "A1", codec.encode(command));
		addRaw(IngestionQueues.RESULTS, "A1", codec.encode(result));

		driver.runUntilQuiet();
		for (int i = 0; i < 3; i++) {
			commandConsumer.reclaimOnce(DETAIL_QUEUE, "other", Duration.ZERO);
			resultConsumer.reclaimOnce("other", Duration.ZERO);
		}
		driver.runUntilQuiet();

		assertThat(pending(DETAIL_QUEUE, IngestionQueues.WORKERS)).isZero();
		assertThat(pending(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR)).isZero();
		assertThat(jdbc.queryForList("select step_type from dead_letter", String.class)).containsExactly("PLACE", "PLACE");
	}

	private long pending(StreamName queue, StreamGroup group) {
		return reader.pendingCount(queue, group);
	}

	private void addRaw(StreamName queue, String externalId, String payload) {
		redis.opsForStream().add(StreamRecords.newRecord().in(queue.key()).ofMap(
				Map.of("eventId", UUID.randomUUID().toString(), "aggregateId", externalId, "payload", payload)));
	}
}
