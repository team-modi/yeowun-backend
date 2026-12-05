package modi.backend.ingestion.domain.throttle;

import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * 한 (큐, 그룹)의 워커가 커맨드를 읽기 전에 허가를 청하는 곳. 허가 한 장이 외부 API 분류 한 번이다.
 *
 * <p>워커는 허가를 먼저 받고 나서 커맨드를 읽는다. 기다리는 동안 커맨드는 큐에 남아 있어서 미확인 목록(PEL)에 들어가지 않고,
 * 넘겨받기(reclaim-idle)에 걸려 다른 워커가 같은 커맨드를 또 부르는 일이 없다.
 */
public interface PermitGate {

	/**
	 * 허가를 한 번 청한다. 한 번에 기다리는 시간은 정책의 waitChunk 이하라, 호출한 쪽은 빈 값을 받으면 종료 여부를 확인하고 다시 청한다.
	 *
	 * @param consumer 청하는 워커의 컨슈머 이름
	 * @return 허가를 받으면 PRIMARY, 마감이 지나 허가 없이 가기로 하면 OVERFLOW, 아직 없으면 빈 값
	 */
	Optional<Lane> acquire(String consumer);

	/** {@link #acquire(String)}와 같되 이번에 기다리는 시간을 atMost 이하로 줄인다. 마감 뒤에는 atMost와 관계없이 기다리지 않는다. */
	Optional<Lane> acquire(String consumer, Duration atMost);

	/**
	 * 넘겨받은 커맨드에 쓸 차선. 허가를 받거나 마감 뒤 OVERFLOW가 나올 때까지 다시 청하되, limit이 지나면 허가 없이 PRIMARY로 간다.
	 * 넘겨받은 커맨드는 이미 미확인 목록에 있어서, 허가를 기다리다 reclaim-idle이 지나면 다른 컨슈머가 또 넘겨받아 외부 API를 두 번
	 * 부른다. 그래서 limit은 reclaim-idle − call-timeout이고, 마지막 한 번은 남은 시간만큼만 기다려 limit을 넘기지 않는다.
	 * 종료 중이면 그만둔다(커맨드는 확인하지 않아 다시 넘겨받는다).
	 */
	default Lane acquireWithin(String consumer, Duration limit, BooleanSupplier running) {
		long deadline = System.nanoTime() + limit.toNanos();
		while (running.getAsBoolean()) {
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0) {
				return Lane.PRIMARY;
			}
			Optional<Lane> lane = acquire(consumer, Duration.ofNanos(remaining));
			if (lane.isPresent()) {
				return lane.get();
			}
		}
		throw new IllegalStateException("stopped while waiting for a permit");
	}
}
