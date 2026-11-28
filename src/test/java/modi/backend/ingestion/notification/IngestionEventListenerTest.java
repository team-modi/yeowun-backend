package modi.backend.ingestion.notification;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.notification.infra.SlackExecutorConfig;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.ingestion.messaging.StreamReader;

/** 슬랙 알림(글 Tier A): 커밋 이후 비동기, 제한된 재시도, 수집에 영향 없음. */
@ExtendWith(OutputCaptureExtension.class)
class IngestionEventListenerTest extends IngestionIntegrationTest {

	@Autowired
	CollectFacade collect;

	@Autowired
	OrchestrationFacade orchestration;

	@Autowired
	IngestionDriver driver;

	@Autowired
	StreamReader reader;

	@Autowired
	TransactionTemplate tx;

	@Test
	void registeredExhibition_isAlertedOnce() {
		collect.register(listed("A1"));
		driver.runUntilQuiet();

		awaitAlerts();
		assertThat(slack.sent()).singleElement().asString().contains("전시 A1");
	}

	@Test
	void rollback_sendsNothing() {
		completeUpToNormalization("A1");

		tx.executeWithoutResult(status -> {
			receive("A1", NORMALIZATION);
			status.setRollbackOnly();
		});

		awaitAlerts();
		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("DISPATCHED");
		assertThat(slack.sent()).isEmpty();
		assertThat(registeredEvents.externalIds()).isEmpty();
	}

	@Test
	void twoFailuresThenSuccess_sendsOnce() {
		slack.failNext(2);
		completeUpToNormalization("A1");

		receive("A1", NORMALIZATION);

		awaitAlerts();
		assertThat(slack.attempts()).isEqualTo(3);
		assertThat(slack.sent()).hasSize(1);
	}

	@Test
	void alwaysFailing_logsError_andStepStaysCompleted(CapturedOutput output) {
		slack.failNext(100);
		completeUpToNormalization("A1");

		receive("A1", NORMALIZATION);

		awaitAlerts();
		assertThat(slack.attempts()).as("처음 1번 + 재시도 3번").isEqualTo(4);
		assertThat(output).contains("슬랙 알림을 보내지 못했습니다").contains("A1");
		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
	}

	@Test
	void slackHanging_doesNotDelayResultHandling() {
		CountDownLatch release = slack.hang();
		completeUpToNormalization("A1");

		long startedAt = System.nanoTime();
		receive("A1", NORMALIZATION);
		Duration took = Duration.ofNanos(System.nanoTime() - startedAt);

		assertThat(took).isLessThan(Duration.ofSeconds(1));
		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		release.countDown();
	}

	@Test
	void queueFull_resultIsStillAcked(CapturedOutput output) {
		CountDownLatch release = slack.hang();
		collect.register(listed("A0"));
		driver.runUntilQuiet();
		for (int i = 0; i < 1000; i++) {
			slackExecutor.execute(() -> { });
		}
		collect.register(listed("A1"));

		driver.runUntilQuiet();

		assertThat(status(jdbc, "A1", NORMALIZATION)).isEqualTo("COMPLETED");
		assertThat(reader.pendingCount(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR)).isZero();
		assertThat(output).contains("알림 큐가 가득 차");
		release.countDown();
	}

	@Test
	void shutdown_waitsForAlertInProgress() throws Exception {
		ThreadPoolTaskExecutor executor = new SlackExecutorConfig().slackExecutor();
		executor.initialize();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch finished = new CountDownLatch(1);
		executor.execute(() -> {
			started.countDown();
			sleep(700);
			finished.countDown();
		});
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		executor.shutdown();

		assertThat(finished.getCount()).as("진행 중이던 알림이 끝난 뒤 종료").isZero();
	}

	@Test
	void anotherListener_needsNoIngestionChange() {
		// 후속 처리는 수집 코드를 고치지 않고 리스너만 더한다. registeredEvents는 테스트가 더한 리스너다.
		collect.register(listed("A1"));
		driver.runUntilQuiet();

		assertThat(registeredEvents.externalIds()).containsExactly("A1");
	}

	@Test
	void deadLetter_isAlertedWithReason() {
		collect.register(listed("A1"));
		faults.fail("A1", DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);

		driver.runUntilQuiet();

		awaitAlerts();
		assertThat(slack.sent()).singleElement().asString().contains("A1").contains("DETAIL_COLLECTION")
				.contains("planned NON_RETRYABLE");
	}

	private void completeUpToNormalization(String externalId) {
		collect.register(listed(externalId));
		receive(externalId, DETAIL_COLLECTION);
		receive(externalId, GENRE_CLASSIFICATION);
		receive(externalId, HOURS_COLLECTION);
	}

	private void receive(String externalId, StepType stepType) {
		orchestration.receiveResult(new StepResult(externalId, stepType, 1, null));
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
