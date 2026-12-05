package modi.backend.ingestion.infra.throttle;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.domain.throttle.GatePolicy;
import modi.backend.ingestion.domain.throttle.ThrottleProperties;
import modi.backend.ingestion.domain.throttle.ThrottleProperties.Mode;
import modi.backend.ingestion.messaging.StreamName;

/**
 * 허가 발급기. 서버마다 돌며 허가 간격(1분 8장이면 7.5초)의 칸마다 허가 스트림에 허가 한 장을 올린다.
 * 다른 배달 루프처럼 비상 정지 스위치(auto-delivery) 뒤에 있고, 게이트가 꺼져 있으면(mode none) 스레드를 띄우지 않는다.
 *
 * <ul>
 *   <li>레코드 ID를 칸의 시작 시각(ms)으로 정한다. 스트림 ID는 커지기만 해야 해서, 같은 칸을 두 번째로 올리는 서버는
 *       "ID가 같거나 작다" 오류를 받는다. 그래서 서버가 몇 대든 칸마다 한 장이고 리더를 뽑지 않는다</li>
 *   <li>MAXLEN 1이라 아무도 가져가지 않으면 새 허가가 앞 허가를 밀어낸다(쉬는 동안 쌓이지 않음)</li>
 *   <li>한 대가 꺼져도 남은 서버가 칸마다 계속 올린다</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.ingestion.messaging", name = "auto-delivery", havingValue = "true")
public class PermitIssuer implements SmartLifecycle {

	private static final String DUPLICATE_SLOT = "equal or smaller";
	private static final Duration MIN_SLEEP = Duration.ofMillis(5);

	private final List<Slot> slots;
	private final StringRedisTemplate redis;
	private final Clock clock;
	private final MeterRegistry meters;
	private final List<Thread> threads = new ArrayList<>();
	private volatile boolean running;

	@Autowired
	public PermitIssuer(ThrottleProperties properties, StringRedisTemplate redis, Clock clock, MeterRegistry meters) {
		this(properties.mode() == Mode.STREAM ? properties.policies() : List.of(), redis, clock, meters);
	}

	PermitIssuer(List<GatePolicy> policies, StringRedisTemplate redis, Clock clock) {
		this(policies, redis, clock, new SimpleMeterRegistry());
	}

	private PermitIssuer(List<GatePolicy> policies, StringRedisTemplate redis, Clock clock, MeterRegistry meters) {
		this.slots = policies.stream().map(Slot::new).toList();
		this.redis = redis;
		this.clock = clock;
		this.meters = meters;
	}

	/** 칸 하나를 올려 본다. 이 서버가 올렸으면 true, 다른 서버가 먼저 올렸으면 false. */
	boolean issue(GatePolicy policy, long slotStartMillis) {
		StreamName permits = RedisStreamGate.permitStreamOf(policy);
		try {
			redis.opsForStream().add(StreamRecords.newRecord().in(permits.key())
					.withId(RecordId.of(slotStartMillis, 0)).ofMap(Map.of("p", "1")), XAddOptions.maxlen(1));
			return true;
		} catch (RedisSystemException failure) {
			if (String.valueOf(failure.getMostSpecificCause().getMessage()).contains(DUPLICATE_SLOT)) {
				return false;
			}
			throw failure;
		}
	}

	@Override
	public void start() {
		running = true;
		for (Slot slot : slots) {
			Thread thread = Thread.ofPlatform().name("permit-issuer-" + slot.policy.stream().key()).daemon(true)
					.unstarted(() -> run(slot));
			threads.add(thread);
			thread.start();
		}
		log.info("허가 발급기를 시작했습니다. gates={}", slots.size());
	}

	@Override
	public void stop() {
		running = false;
		threads.forEach(Thread::interrupt);
		for (Thread thread : threads) {
			try {
				thread.join(3000);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		}
		threads.clear();
		slots.forEach(slot -> log.info("허가 발급기 종료. stream={} issued={} skipped={}", slot.policy.stream().key(),
				slot.issued.get(), slot.skipped.get()));
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	private void run(Slot slot) {
		long interval = slot.policy.permitInterval().toMillis();
		long last = Long.MIN_VALUE;
		while (running) {
			long now = clock.millis();
			long current = Math.floorDiv(now, interval);
			if (current > last) {
				try {
					boolean issued = issue(slot.policy, current * interval);
					(issued ? slot.issued : slot.skipped).incrementAndGet();
					meters.counter("yeowun.ingestion.permits.issued", "stream", slot.policy.stream().key(), "result",
							issued ? "issued" : "skipped").increment();
				} catch (RuntimeException failure) {
					log.warn("허가를 올리지 못했습니다. 다음 칸에 다시 올립니다. stream={}", slot.policy.stream().key(), failure);
				}
				last = current;
			}
			sleep(Duration.ofMillis(Math.max((current + 1) * interval - clock.millis(), 0)));
		}
	}

	/** 아주 짧은 값은 MIN_SLEEP으로 올려 헛돌지 않게 한다. 끼어들면(종료) 깨어나 표시만 남긴다. */
	private static void sleep(Duration duration) {
		Duration actual = duration.compareTo(MIN_SLEEP) < 0 ? MIN_SLEEP : duration;
		try {
			Thread.sleep(actual.toMillis());
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	private static final class Slot {

		private final GatePolicy policy;
		private final AtomicLong issued = new AtomicLong();
		private final AtomicLong skipped = new AtomicLong();

		private Slot(GatePolicy policy) {
			this.policy = policy;
		}
	}
}
