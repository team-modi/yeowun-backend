package modi.backend.ingestion.infra.throttle;

import java.time.Duration;
import java.util.Optional;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import modi.backend.ingestion.domain.throttle.GatePolicy;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.domain.throttle.PermitGate;

/**
 * 허가를 청한 결과를 센다(yeowun.ingestion.permit.acquire.calls). lane은 PRIMARY, OVERFLOW, 아직 없어 다시 청한 WAIT이다.
 * 한 번 청하는 데 걸린 시간(기다림 포함)은 yeowun.ingestion.permit.acquire 타이머에 남는다.
 */
final class MeteredPermitGate implements PermitGate {

	private final PermitGate delegate;
	private final Counter primary;
	private final Counter overflow;
	private final Counter waited;
	private final Timer took;

	MeteredPermitGate(PermitGate delegate, GatePolicy policy, MeterRegistry meters) {
		this.delegate = delegate;
		String stream = policy.stream().key();
		String group = policy.group().key();
		this.primary = counter(meters, stream, group, "PRIMARY");
		this.overflow = counter(meters, stream, group, "OVERFLOW");
		this.waited = counter(meters, stream, group, "WAIT");
		this.took = Timer.builder("yeowun.ingestion.permit.acquire").tag("stream", stream).tag("group", group)
				.register(meters);
	}

	@Override
	public Optional<Lane> acquire(String consumer) {
		Optional<Lane> lane = took.record(() -> delegate.acquire(consumer));
		count(lane);
		return lane;
	}

	@Override
	public Optional<Lane> acquire(String consumer, Duration atMost) {
		Optional<Lane> lane = took.record(() -> delegate.acquire(consumer, atMost));
		count(lane);
		return lane;
	}

	private void count(Optional<Lane> lane) {
		(lane.isEmpty() ? waited : lane.get() == Lane.PRIMARY ? primary : overflow).increment();
	}

	private static Counter counter(MeterRegistry meters, String stream, String group, String lane) {
		return Counter.builder("yeowun.ingestion.permit.acquire.calls").tag("stream", stream).tag("group", group)
				.tag("lane", lane).register(meters);
	}
}
