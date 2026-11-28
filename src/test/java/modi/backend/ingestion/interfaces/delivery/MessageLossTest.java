package modi.backend.ingestion.interfaces.delivery;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.attemptNo;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.OutboxRelay;

/** 큐에서 메시지가 사라진 경우(글 문제 1: outbox가 막지 못하는 유실은 타임아웃 재지시가 맡는다). */
class MessageLossTest extends IngestionIntegrationTest {

	/** 상세 단계의 응답 기한(app.ingestion.steps.detail-collection.timeout). */
	private static final Duration DETAIL_TIMEOUT = Duration.ofSeconds(305);

	@Autowired
	CollectFacade collect;

	@Autowired
	OutboxRelay relay;

	@Autowired
	StepCommandConsumer commandConsumer;

	@Autowired
	IngestionDriver driver;

	@Test
	void commandLostInQueue_isRedispatchedByTimeout() {
		collect.register(listed("A1"));
		relay.relay(100);
		redis.delete(IngestionQueues.commandOf(DETAIL_COLLECTION).key());

		driver.runUntilQuiet();
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");

		clock.advance(DETAIL_TIMEOUT.plusSeconds(1));
		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(attemptNo(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo(2);
	}

	@Test
	void resultLostInQueue_isRecoveredByRedispatch_callingExternalApiAgain() {
		collect.register(listed("A1"));
		relay.relay(100);
		commandConsumer.pollOnce(IngestionQueues.commandOf(DETAIL_COLLECTION), "w", null);
		relay.relay(100);
		redis.delete(IngestionQueues.RESULTS.key());
		driver.runUntilQuiet();
		assertThat(status(jdbc, "A1", DETAIL_COLLECTION)).isEqualTo("DISPATCHED");

		clock.advance(DETAIL_TIMEOUT.plusSeconds(1));
		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		// 재지시는 확인하지 않고 다시 지시한 것(새 메시지 ID)이라 외부 API를 다시 부르고, 스냅샷은 그 시도의 값이 된다.
		assertThat(faults.callsOf("A1", DETAIL_COLLECTION)).isEqualTo(2);
		assertThat(jdbc.queryForObject("select attempt_no from culture_detail_snapshot", Integer.class)).isEqualTo(2);
	}

	@Test
	void ackedRecord_isRemovedFromStream() {
		collect.register(listed("A1"));
		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(redis.opsForStream().size(IngestionQueues.commandOf(DETAIL_COLLECTION).key())).isZero();
		assertThat(redis.opsForStream().size(IngestionQueues.RESULTS.key())).isZero();
	}
}
