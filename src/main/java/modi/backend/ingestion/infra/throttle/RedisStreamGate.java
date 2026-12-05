package modi.backend.ingestion.infra.throttle;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import modi.backend.ingestion.domain.throttle.GatePolicy;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.domain.throttle.PermitGate;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * Redis 허가 스트림과 줄 서기. 발급기({@link PermitIssuer})가 허가를 올리고, 워커는 허가 스트림을 XREADGROUP BLOCK으로 읽어 기다린다.
 *
 * <ul>
 *   <li>마감 전: BLOCK을 waitChunk와 마감까지 남은 시간 중 짧은 쪽으로 걸고 기다린다. 기다리는 동안 워커는 Redis에 붙잡혀 있고,
 *       허가가 올라오면 먼저 기다린 워커가 받는다</li>
 *   <li>마감 뒤: BLOCK 없이 한 번만 읽는다(BLOCK 0은 무한 대기라 빼야 한다). 허가가 있으면 PRIMARY, 없으면 OVERFLOW</li>
 *   <li>NOACK로 읽어 미확인 목록에 남기지 않는다. 잃어버린 허가는 호출이 줄어드는 쪽이라 넘겨받지 않는다</li>
 * </ul>
 */
final class RedisStreamGate implements PermitGate {

	private static final Duration MIN_BLOCK = Duration.ofMillis(1);

	private final GatePolicy policy;
	private final StringRedisTemplate redis;
	private final StreamReader reader;
	private final Clock clock;
	private final StreamName permits;

	RedisStreamGate(GatePolicy policy, StringRedisTemplate redis, StreamReader reader, Clock clock) {
		this.policy = policy;
		this.redis = redis;
		this.reader = reader;
		this.clock = clock;
		this.permits = permitStreamOf(policy);
	}

	/** 커맨드 큐 collect.cmd.genre의 허가 스트림은 collect.permit.genre다. */
	static StreamName permitStreamOf(GatePolicy policy) {
		String key = policy.stream().key();
		return new StreamName(key.contains(".cmd.") ? key.replaceFirst("\\.cmd\\.", ".permit.") : key + ".permit");
	}

	@Override
	public Optional<Lane> acquire(String consumer) {
		return acquire(consumer, policy.waitChunk());
	}

	@Override
	public Optional<Lane> acquire(String consumer, Duration atMost) {
		LocalTime now = LocalTime.now(clock);
		Duration budget = policy.waitBudget(now);
		StreamReadOptions options = StreamReadOptions.empty().count(1).autoAcknowledge();
		if (!budget.isZero()) {
			Duration block = budget.compareTo(atMost) <= 0 ? budget : atMost;
			options = options.block(block.compareTo(MIN_BLOCK) < 0 ? MIN_BLOCK : block);
		}
		if (!read(consumer, options).isEmpty()) {
			return Optional.of(Lane.PRIMARY);
		}
		return budget.isZero() ? Optional.of(Lane.OVERFLOW) : Optional.empty();
	}

	StreamName permits() {
		return permits;
	}

	private List<MapRecord<String, Object, Object>> read(String consumer, StreamReadOptions options) {
		try {
			return readOnce(consumer, options);
		} catch (RedisSystemException failure) {
			if (!String.valueOf(failure.getMostSpecificCause().getMessage()).contains("NOGROUP")) {
				throw failure;
			}
			reader.ensureGroup(permits, policy.group());
			return readOnce(consumer, options);
		}
	}

	private List<MapRecord<String, Object, Object>> readOnce(String consumer, StreamReadOptions options) {
		List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
				Consumer.from(policy.group().key(), consumer), options,
				StreamOffset.create(permits.key(), ReadOffset.lastConsumed()));
		return records == null ? List.of() : records;
	}
}
