package modi.backend.ingestion.messaging.infra;

import java.util.Map;

import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamPublisher;

/** 발행 포트의 Redis Streams 어댑터. XADD 한 번이 전부다. */
@Component
@RequiredArgsConstructor
public class RedisStreamPublisher implements StreamPublisher {

	private final StringRedisTemplate redisTemplate;

	@Override
	public void publish(StreamName stream, Map<String, String> fields) {
		RecordId id = redisTemplate.opsForStream().add(StreamRecords.newRecord().in(stream.key()).ofMap(fields));
		if (id == null) {
			throw new IllegalStateException("XADD returned no id for " + stream.key());
		}
	}
}
