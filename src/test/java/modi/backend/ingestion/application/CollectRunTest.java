package modi.backend.ingestion.application;

import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/** 하루 한 번의 목록 수집. 정해진 시각에 앱이 없거나 목록 API가 실패해도 그날 안에 이어서 한다. */
class CollectRunTest extends IngestionIntegrationTest {

	private static final LocalDateTime BEFORE_START = LocalDateTime.of(2026, 11, 26, 0, 59);
	private static final LocalDateTime START = LocalDateTime.of(2026, 11, 26, 1, 0);

	@Autowired
	CollectFacade collect;

	@Autowired
	DeadLetterFacade deadLetters;

	@Autowired
	IngestionDriver driver;

	@Autowired
	TransactionTemplate tx;

	@BeforeEach
	void catalogOfThree() {
		clock.set(START);
		faults.answerCatalog(exhibitions(3));
	}

	@Test
	void beforeStartTime_doesNothing() {
		clock.set(BEFORE_START);

		assertThat(collect.collectIfDue()).isFalse();
		assertThat(faults.catalogCalls()).isZero();
	}

	@Test
	void appDownAtStartTime_collectsAfterBoot() {
		// 01:00에 배포 중이라 앱이 없었다. 01:07에 처음 확인한다.
		clock.set(START.plusMinutes(7));

		assertThat(collect.collectIfDue()).isTrue();

		assertThat(run()).containsEntry("status", "COMPLETED").containsEntry("fetched", 3).containsEntry("created", 3)
				.containsEntry("attempt_count", 1);
		assertThat(stepCount()).isEqualTo(12);
	}

	@Test
	void completedToday_isNotCollectedAgain() {
		collect.collectIfDue();
		clock.advance(Duration.ofHours(3));

		assertThat(collect.collectIfDue()).isFalse();
		assertThat(faults.catalogCalls()).isEqualTo(1);

		clock.advance(Duration.ofHours(21));
		assertThat(collect.collectIfDue()).as("다음 날은 다시 수집").isTrue();
	}

	@Test
	void twoServersAtOnce_callCatalogOnce() throws Exception {
		CountDownLatch insideCall = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		faults.beforeCatalogCall(() -> {
			insideCall.countDown();
			await(release);
		});
		ExecutorService servers = Executors.newFixedThreadPool(1);
		Future<Boolean> first = servers.submit(() -> collect.collectIfDue());
		assertThat(insideCall.await(10, TimeUnit.SECONDS)).isTrue();

		assertThat(collect.collectIfDue()).as("첫 서버가 부르는 동안 둘째 서버").isFalse();

		release.countDown();
		assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
		servers.shutdown();
		assertThat(faults.catalogCalls()).isEqualTo(1);
	}

	@Test
	void catalogFailure_isRetriedWithBackoff_thenCompleted() {
		faults.failCatalog(2);

		collect.collectIfDue();
		assertThat(run()).containsEntry("status", "RETRY_WAITING").containsEntry("attempt_count", 1);
		assertThat((String) run().get("last_error")).contains("planned");
		assertThat(collect.collectIfDue()).as("재시도 시각 전").isFalse();

		clock.advance(Duration.ofMinutes(1));
		collect.collectIfDue();
		assertThat(run()).containsEntry("status", "RETRY_WAITING").containsEntry("attempt_count", 2);
		clock.advance(Duration.ofMinutes(1));
		assertThat(collect.collectIfDue()).as("두 번째는 2분을 기다린다").isFalse();
		clock.advance(Duration.ofMinutes(1));
		collect.collectIfDue();

		assertThat(run()).containsEntry("status", "COMPLETED").containsEntry("attempt_count", 3)
				.containsEntry("created", 3);
	}

	@Test
	void processDiedMidway_isResumedAfterLease() {
		// 목록을 받아 2건을 등록한 뒤 종료됐다: 실행 기록은 RUNNING으로 남고 나머지 1건이 빠져 있다.
		jdbc.update("insert into collect_run (run_date, status, attempt_count, next_check_at, started_at) "
				+ "values ('2026-11-26', 'RUNNING', 1, ?, ?)", START.plusMinutes(5), START);
		collect.register(exhibitions(3).get(0));
		collect.register(exhibitions(3).get(1));

		assertThat(collect.collectIfDue()).as("선점이 끝나기 전").isFalse();
		clock.advance(Duration.ofMinutes(5));
		assertThat(collect.collectIfDue()).isTrue();

		assertThat(run()).containsEntry("status", "COMPLETED").containsEntry("created", 1).containsEntry("attempt_count", 2);
		assertThat(stepCount()).isEqualTo(12);
	}

	@Test
	void slowRunThatLostItsLease_doesNotOverwriteTheNewOwner() throws Exception {
		CountDownLatch insideCall = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		faults.beforeCatalogCall(() -> {
			if (insideCall.getCount() > 0) {
				insideCall.countDown();
				await(release);
				throw new IllegalStateException("slow call failed");
			}
		});
		ExecutorService slowServer = Executors.newFixedThreadPool(1);
		Future<Boolean> slow = slowServer.submit(() -> collect.collectIfDue());
		assertThat(insideCall.await(10, TimeUnit.SECONDS)).isTrue();
		clock.advance(Duration.ofMinutes(6));

		assertThat(collect.collectIfDue()).isTrue();
		assertThat(run()).containsEntry("status", "COMPLETED").containsEntry("attempt_count", 2);
		release.countDown();
		slow.get(10, TimeUnit.SECONDS);
		slowServer.shutdown();

		assertThat(run()).as("늦게 실패한 첫 실행이 완료를 되돌리지 않는다").containsEntry("status", "COMPLETED");
	}

	@Test
	void everyAttemptFails_isHaltedAndInDlq_andCanBeReprocessed() {
		faults.failCatalog(100);
		for (int i = 0; i < 8; i++) {
			collect.collectIfDue();
			clock.advance(Duration.ofMinutes(31));
		}
		assertThat(run()).containsEntry("status", "HALTED").containsEntry("attempt_count", 8);
		assertThat(collect.collectIfDue()).isFalse();

		driver.runUntilQuiet();
		Map<String, Object> deadLetter = jdbc.queryForMap("select * from dead_letter");
		assertThat(deadLetter).containsEntry("kind", "COLLECT_RUN").containsEntry("payload", "2026-11-26");

		faults.clear();
		faults.answerCatalog(exhibitions(3));
		assertThat(deadLetters.reprocess(((Number) deadLetter.get("id")).longValue()))
				.isEqualTo(DeadLetterFacade.ReprocessOutcome.RESUMED);
		assertThat(run()).containsEntry("status", "PENDING").containsEntry("attempt_count", 0);
		assertThat(collect.collectIfDue()).isTrue();
		assertThat(run()).containsEntry("status", "COMPLETED").containsEntry("created", 3);
	}

	@Test
	void processDyingOnEveryAttempt_isHaltedToo() {
		jdbc.update("insert into collect_run (run_date, status, attempt_count, next_check_at, started_at) "
				+ "values ('2026-11-26', 'RUNNING', 8, ?, ?)", START, START);

		assertThat(collect.collectIfDue()).isFalse();

		assertThat(run()).containsEntry("status", "HALTED").containsEntry("last_error", "LEASE_EXPIRED");
		assertThat(faults.catalogCalls()).isZero();
		assertThat(jdbc.queryForObject("select count(*) from outbox where stream = 'collect.dlq'", Integer.class)).isEqualTo(1);
	}

	@Test
	void oneBadExhibition_doesNotStopTheRest_andIsRecorded() {
		CatalogExhibitionData tooLong = listed("BAD", "가".repeat(501), "전시장");
		faults.answerCatalog(List.of(exhibitions(3).get(0), tooLong, exhibitions(3).get(2)));

		collect.collectIfDue();

		assertThat(run()).containsEntry("status", "COMPLETED").containsEntry("fetched", 3).containsEntry("created", 2);
		assertThat((String) run().get("last_error")).contains("BAD");
		assertThat(jdbc.queryForObject("select count(*) from ingestion_step where external_id = 'BAD'", Integer.class)).isZero();
	}

	@Test
	void collectIfDue_insideTransaction_isRejected() {
		assertThatThrownBy(() -> tx.executeWithoutResult(status -> collect.collectIfDue()))
				.isInstanceOf(IllegalTransactionStateException.class);
	}

	private Map<String, Object> run() {
		return jdbc.queryForMap("select * from collect_run where run_date = '2026-11-26'");
	}

	private int stepCount() {
		return jdbc.queryForObject("select count(*) from ingestion_step", Integer.class);
	}

	private static List<CatalogExhibitionData> exhibitions(int count) {
		return IntStream.range(0, count).mapToObj(i -> listed("L" + i)).toList();
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
