package modi.backend.ingestion.application;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.attemptNo;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.outbox;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.PayloadCodec;

/** 서버 두 대가 같은 전시를 동시에 처리하는 상황(글 문제 4). 두 스레드가 장벽에서 함께 출발한다. */
class OrchestrationConcurrencyTest extends IngestionIntegrationTest {

	/** 상세 단계의 응답 기한(app.ingestion.steps.detail-collection.timeout). */
	private static final Duration DETAIL_TIMEOUT = Duration.ofSeconds(305);

	private static final int ROUNDS = 200;

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestration;

	@Autowired
	PayloadCodec codec;

	private final ExecutorService servers = Executors.newFixedThreadPool(2);

	@AfterEach
	void stopServers() {
		servers.shutdownNow();
	}

	@Test
	void duplicateResultsAtOnce_dispatchNextStepOnce() throws Exception {
		// 동시 지시 상한에 걸리지 않게 전시 하나를 끝까지 보낸 뒤 다음 전시로 간다.
		for (int i = 0; i < ROUNDS; i++) {
			String externalId = "J" + i;
			collect.register(listed(externalId));
			receive(externalId, DETAIL_COLLECTION);
			receive(externalId, HOURS_COLLECTION);

			bothAtOnce(() -> receive(externalId, GENRE_CLASSIFICATION), () -> receive(externalId, GENRE_CLASSIFICATION));

			assertThat(attemptNo(jdbc, externalId, NORMALIZATION)).as(externalId).isEqualTo(1);
			receive(externalId, NORMALIZATION);
		}
		assertThat(outbox(jdbc, codec, IngestionQueues.commandOf(NORMALIZATION))).hasSize(ROUNDS);
	}

	@Test
	void completionAndRedispatchAtOnce_neverRevertsToDispatched() throws Exception {
		for (int i = 0; i < ROUNDS; i++) {
			String externalId = "R" + i;
			collect.register(listed(externalId));
			clock.advance(DETAIL_TIMEOUT.plusSeconds(1));

			bothAtOnce(() -> receive(externalId, DETAIL_COLLECTION), () -> orchestration.redispatchOverdueSteps());

			assertThat(status(jdbc, externalId, DETAIL_COLLECTION)).as(externalId).isEqualTo("COMPLETED");
			receive(externalId, GENRE_CLASSIFICATION);
			receive(externalId, HOURS_COLLECTION);
			receive(externalId, NORMALIZATION);
		}
	}

	@Test
	void sameExhibitionRegisteredByTwoServers_createsStepsOnce() throws Exception {
		for (int i = 0; i < 50; i++) {
			String externalId = "S" + i;

			List<Object> created = bothAtOnce(() -> collect.register(listed(externalId)),
					() -> collect.register(listed(externalId)));

			assertThat(created).as(externalId).containsExactlyInAnyOrder(true, false);
			assertThat(jdbc.queryForObject("select count(*) from ingestion_step where external_id = ?", Integer.class,
					externalId)).isEqualTo(4);
			assertThat(outbox(jdbc, codec, IngestionQueues.commandOf(DETAIL_COLLECTION), externalId)).hasSize(1);
			receive(externalId, DETAIL_COLLECTION);
			receive(externalId, GENRE_CLASSIFICATION);
			receive(externalId, HOURS_COLLECTION);
			receive(externalId, NORMALIZATION);
		}
	}

	@Test
	void resultHandling_doesNotBlockNeighborInsert() throws Exception {
		collect.register(listed("N1"));
		collect.register(listed("N9"));
		CountDownLatch insideTransaction = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Thread resultThread = Thread.ofPlatform().unstarted(() -> receive("N1", DETAIL_COLLECTION));
		// 결과 처리 트랜잭션을 outbox에 쓴 시점(커밋 전)에 붙든다.
		outboxHook.onAppend(event -> {
			if (Thread.currentThread() == resultThread) {
				insideTransaction.countDown();
				await(release);
			}
		});
		resultThread.start();
		assertThat(insideTransaction.await(10, TimeUnit.SECONDS)).isTrue();

		// N1과 N9 사이의 전시를 등록한다. 옆 전시의 등록은 N1의 결과 처리를 기다리지 않아야 한다.
		Future<Boolean> neighbor = servers.submit(() -> collect.register(listed("N5")));
		try {
			assertThat(neighbor.get(3, TimeUnit.SECONDS)).isTrue();
		} finally {
			release.countDown();
			resultThread.join(10_000);
		}
	}

	private boolean receive(String externalId, StepType stepType) {
		orchestration.receiveResult(new StepResult(externalId, stepType, 1, null));
		return true;
	}

	private List<Object> bothAtOnce(Callable<?> first, Callable<?> second) throws Exception {
		CyclicBarrier barrier = new CyclicBarrier(2);
		List<Future<?>> futures = new ArrayList<>();
		for (Callable<?> task : List.of(first, second)) {
			futures.add(servers.submit(() -> {
				barrier.await(10, TimeUnit.SECONDS);
				return task.call();
			}));
		}
		List<Object> results = new ArrayList<>();
		for (Future<?> future : futures) {
			results.add(future.get(30, TimeUnit.SECONDS));
		}
		return results;
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
