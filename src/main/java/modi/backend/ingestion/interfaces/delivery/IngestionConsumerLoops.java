package modi.backend.ingestion.interfaces.delivery;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.IntSupplier;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.IngestionProperties;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.domain.throttle.PermitGate;
import modi.backend.ingestion.domain.throttle.PermitGates;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamName;

/**
 * 수집 모듈의 실행 주체들. auto-delivery가 켜졌을 때만 뜬다(테스트는 끄고 한 번 실행 메서드를 직접 민다).
 *
 * <ul>
 *   <li>오케스트레이터: 결과 소비 스레드(results개)와 재지시 스레드 하나</li>
 *   <li>워커: 순서에 있는 단계마다 설정한 워커 수만큼의 스레드(장르처럼 느린 단계만 따로 늘리거나 줄인다). 허가 게이트가 걸린
 *       큐(장르)의 워커는 허가를 먼저 받고 커맨드를 한 건 읽는다</li>
 *   <li>DLQ: 처리 불가 메시지를 보관하는 스레드 하나</li>
 * </ul>
 * 큐를 읽는 스레드는 모두 10초마다 다른 컨슈머가 남긴 미확인 메시지를 넘겨받는다.
 * 릴레이는 메시징 기반(OutboxRelayLoop), 알림은 알림 모듈이 따로 돌린다.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.ingestion.messaging", name = "auto-delivery", havingValue = "true")
@RequiredArgsConstructor
public class IngestionConsumerLoops implements SmartLifecycle {

	private static final Duration RECLAIM_INTERVAL = Duration.ofSeconds(10);

	private final OrchestrationFacade orchestration;
	private final StepCommandConsumer commandConsumer;
	private final StepResultConsumer resultConsumer;
	private final DeadLetterConsumer deadLetterConsumer;
	private final StreamGroupInitializer groups;
	private final IngestionPolicy policy;
	private final IngestionProperties ingestion;
	private final MessagingProperties messaging;
	private final PermitGates gates;

	private final List<Thread> threads = new ArrayList<>();
	private volatile boolean running;

	@Override
	public void start() {
		ensureGroups();
		running = true;
		String id = messaging.instanceId();
		Duration block = messaging.consumer().block();
		Duration reclaimIdle = messaging.reclaimIdle();
		spawn("redispatch", () -> every(ingestion.redispatch().interval(), orchestration::redispatchOverdueSteps));
		for (int i = 0; i < ingestion.consumers().results(); i++) {
			String consumer = "%s-results-%d".formatted(id, i);
			spawn("results-" + i, () -> consume(() -> resultConsumer.pollOnce(consumer, block),
					() -> resultConsumer.reclaimOnce(consumer, reclaimIdle)));
		}
		for (StepType stepType : policy.flow().stepTypes()) {
			StreamName stream = IngestionQueues.commandOf(stepType);
			Optional<PermitGate> gate = gates.of(stream, IngestionQueues.WORKERS);
			for (int i = 0; i < policy.policyOf(stepType).workers(); i++) {
				String consumer = "%s-%s-%d".formatted(id, stepType.queueSuffix(), i);
				if (gate.isPresent()) {
					PermitGate permits = gate.get();
					spawn(stepType.queueSuffix() + "-worker-" + i,
							() -> consume(() -> permits.acquire(consumer)
											.map(lane -> commandConsumer.pollOnce(stream, consumer, block, lane))
											.orElse(0),
									() -> commandConsumer.reclaimOnce(stream, consumer, reclaimIdle,
											() -> awaitLane(permits, consumer))));
				} else {
					spawn(stepType.queueSuffix() + "-worker-" + i,
							() -> consume(() -> commandConsumer.pollOnce(stream, consumer, block),
									() -> commandConsumer.reclaimOnce(stream, consumer, reclaimIdle)));
				}
			}
		}
		String keeper = id + "-dead-letters";
		spawn("dead-letters", () -> consume(() -> deadLetterConsumer.pollOnce(keeper, block),
				() -> deadLetterConsumer.reclaimOnce(keeper, reclaimIdle)));
		log.info("수집 모듈 실행 주체를 시작했습니다. instance={} threads={}", id, threads.size());
	}

	@Override
	public void stop() {
		running = false;
		threads.forEach(Thread::interrupt);
		for (Thread thread : threads) {
			try {
				thread.join(5000);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		}
		threads.clear();
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	/**
	 * 그룹을 만들지 못해도(Redis가 기동 때 내려가 있음) 앱은 뜬다. 소비 루프는 1초마다 다시 읽고, 그때 그룹이 없으면 읽는 쪽이
	 * NOGROUP을 보고 그룹을 만든다.
	 */
	private void ensureGroups() {
		try {
			groups.ensureAll();
		} catch (RuntimeException failure) {
			log.warn("수집 컨슈머 그룹을 만들지 못했습니다. 소비 루프가 다시 읽을 때 만듭니다.", failure);
		}
	}

	/** 넘겨받은 커맨드에 쓸 허가. 받을 때까지(마감 뒤면 OVERFLOW까지) 다시 청하고, 종료 중이면 그만둔다. */
	private Lane awaitLane(PermitGate permits, String consumer) {
		while (running) {
			Optional<Lane> lane = permits.acquire(consumer);
			if (lane.isPresent()) {
				return lane.get();
			}
		}
		throw new IllegalStateException("stopped while waiting for a permit");
	}

	private void every(Duration interval, Runnable task) {
		while (running) {
			try {
				task.run();
			} catch (RuntimeException failure) {
				log.warn("주기 작업 중 오류", failure);
			}
			sleep(interval);
		}
	}

	/** 새 메시지를 읽되, 일정 간격마다 다른 컨슈머가 남긴 미확인 메시지를 먼저 넘겨받는다. */
	private void consume(IntSupplier poll, IntSupplier reclaim) {
		long lastReclaim = System.nanoTime();
		while (running) {
			try {
				if (System.nanoTime() - lastReclaim >= RECLAIM_INTERVAL.toNanos()) {
					reclaim.getAsInt();
					lastReclaim = System.nanoTime();
				}
				poll.getAsInt();
			} catch (RuntimeException failure) {
				if (running) {
					log.warn("큐 소비 중 오류", failure);
					sleep(Duration.ofSeconds(1));
				}
			}
		}
	}

	private void spawn(String name, Runnable body) {
		Thread thread = Thread.ofPlatform().name("ingestion-" + name).daemon(true).unstarted(body);
		threads.add(thread);
		thread.start();
	}

	private static void sleep(Duration duration) {
		try {
			Thread.sleep(duration.toMillis());
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
