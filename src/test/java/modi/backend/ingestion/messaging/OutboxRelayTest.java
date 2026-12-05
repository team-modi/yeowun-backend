package modi.backend.ingestion.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.ingestion.support.IngestionIntegrationTest;

/** outbox 릴레이: 상태 변경과 같은 트랜잭션에 쓴 메시지를 Redis Streams로 한 번씩 보낸다(앱 두 대가 함께 돌아도). */
class OutboxRelayTest extends IngestionIntegrationTest {

	@Autowired
	OutboxAppender appender;

	@Autowired
	OutboxRelay relay;

	@Autowired
	OutboxRepository outboxRepository;

	@Autowired
	TransactionTemplate tx;

	@Test
	void relay_addsRecordToStream_andMarksRowSent() {
		tx.executeWithoutResult(status -> appender.append(new StreamName("collect.test.genre"), "A1", Map.of("attemptNo", "1")));

		int sent = relay.relay(100);

		assertThat(sent).isEqualTo(1);
		List<MapRecord<String, Object, Object>> records = redis.opsForStream()
				.read(StreamOffset.fromStart("collect.test.genre"));
		assertThat(records).hasSize(1);
		Map<Object, Object> fields = records.getFirst().getValue();
		assertThat(fields.get("aggregateId")).isEqualTo("A1");
		assertThat(fields.get("eventId")).isNotNull();
		assertThat((String) fields.get("payload")).contains("\"attemptNo\":\"1\"");
		assertThat(jdbc.queryForObject("select status from outbox", String.class)).isEqualTo("SENT");
		assertThat(relay.relay(100)).isZero();
	}

	@Test
	void appendOutsideTransaction_isRejected() {
		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> appender.append(new StreamName("collect.test.genre"), "A1", Map.of()))
				.isInstanceOf(RuntimeException.class);
	}

	@Test
	void relayWaitingOnRedis_doesNotBlockNewOutboxInserts() throws Exception {
		tx.executeWithoutResult(status -> {
			for (int i = 0; i < 3; i++) {
				appender.append(new StreamName("collect.test.detail"), "A" + i, Map.of());
			}
		});
		// Redis 쓰기를 1.5초 멈춰, 릴레이가 행을 잡은 채 XADD에서 기다리게 한다.
		redis.execute((RedisConnection connection) -> connection.execute("CLIENT", "PAUSE".getBytes(),
				"1500".getBytes(), "WRITE".getBytes()));
		ExecutorService pool = Executors.newSingleThreadExecutor();
		Future<Integer> relaying = pool.submit(() -> relay.relay(100));
		Thread.sleep(300);

		long started = System.nanoTime();
		tx.executeWithoutResult(status -> {
			jdbc.execute("set session innodb_lock_wait_timeout = 1");
			try {
				appender.append(new StreamName("collect.test.genre"), "B1", Map.of());
			} finally {
				jdbc.execute("set session innodb_lock_wait_timeout = 50");
			}
		});
		long waitedMillis = (System.nanoTime() - started) / 1_000_000;

		assertThat(waitedMillis).isLessThan(500);
		assertThat(relaying.get()).isEqualTo(3);
		pool.shutdown();
	}

	@Test
	void publishFailsMidBatch_keepsEarlierSent() {
		appendFive();
		List<String> published = new ArrayList<>();
		OutboxRelay failing = relayWith(Duration.ofSeconds(3), (stream, fields) -> {
			if (published.size() == 2) {
				throw new RedisConnectionFailureException("redis down");
			}
			published.add(fields.get("aggregateId"));
		});

		Integer sent = tx.execute(status -> failing.relay(100));

		assertThat(sent).isEqualTo(2);
		assertThat(statuses()).containsExactly("SENT", "SENT", "PENDING", "PENDING", "PENDING");
	}

	@Test
	void messageThatCannotBePublished_doesNotBlockOthers() {
		appendFive();
		OutboxRelay failing = relayWith(Duration.ofSeconds(3), (stream, fields) -> {
			if (fields.get("aggregateId").equals("A0")) {
				throw new IllegalStateException("WRONGTYPE");
			}
		});

		Integer sent = tx.execute(status -> failing.relay(100));

		assertThat(sent).isEqualTo(4);
		assertThat(statuses()).containsExactly("PENDING", "SENT", "SENT", "SENT", "SENT");
	}

	@Test
	void slowRedis_stopsAtBatchDeadline() {
		appendFive();
		OutboxRelay slow = relayWith(Duration.ofMillis(500), (stream, fields) -> sleep(300));

		Integer sent = tx.execute(status -> slow.relay(100));

		assertThat(sent).as("300ms씩 두 번 보내고 기한 500ms를 넘겨 멈춘다").isEqualTo(2);
		assertThat(statuses()).containsExactly("SENT", "SENT", "PENDING", "PENDING", "PENDING");
	}

	@Test
	void twoRelaysAtOnce_sendEachRowExactlyOnce() throws Exception {
		tx.executeWithoutResult(status -> {
			for (int i = 0; i < 300; i++) {
				appender.append(new StreamName("collect.test.detail"), "A" + i, Map.of());
			}
		});
		CountDownLatch start = new CountDownLatch(1);
		Callable<Integer> drain = () -> {
			start.await();
			int total = 0;
			int sent;
			while ((sent = relay.relay(20)) > 0) {
				total += sent;
			}
			return total;
		};
		ExecutorService pool = Executors.newFixedThreadPool(2);
		List<Future<Integer>> results = new ArrayList<>();
		results.add(pool.submit(drain));
		results.add(pool.submit(drain));
		start.countDown();
		int total = results.get(0).get() + results.get(1).get();
		pool.shutdown();

		assertThat(total).isEqualTo(300);
		assertThat(redis.opsForStream().size("collect.test.detail")).isEqualTo(300);
	}

	private void appendFive() {
		tx.executeWithoutResult(status -> {
			for (int i = 0; i < 5; i++) {
				appender.append(new StreamName("collect.test.detail"), "A" + i, Map.of());
			}
		});
	}

	private OutboxRelay relayWith(Duration batchDeadline, StreamPublisher publisher) {
		MessagingProperties properties = new MessagingProperties(false, "test",
				new MessagingProperties.Relay(Duration.ofMillis(200), 100, batchDeadline), null, null, 0, null, 0);
		return new OutboxRelay(outboxRepository, publisher, properties, clock);
	}

	private List<String> statuses() {
		return jdbc.queryForList("select status from outbox order by id", String.class);
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
