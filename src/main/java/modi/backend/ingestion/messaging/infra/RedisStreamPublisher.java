package modi.backend.ingestion.messaging.infra;

import java.util.Map;

import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamPublisher;

/**
 * 발행 포트의 Redis Streams 어댑터. XADD 한 번이 전부다.
 * 넣을 때마다 스트림을 상한(stream-max-length) 근처로 대략 자른다(MAXLEN ~). 정확히 자르면(=) 노드를 쪼개야 해 비싸고,
 * 대략 자르면 다 지울 수 있는 노드만 통째로 버린다.
 */
@Component
@RequiredArgsConstructor
public class RedisStreamPublisher implements StreamPublisher {

	private final StringRedisTemplate redisTemplate;
	private final MessagingProperties properties;

	@Override
	public void publish(StreamName stream, Map<String, String> fields) {
		RecordId id = redisTemplate.opsForStream().add(StreamRecords.newRecord().in(stream.key()).ofMap(fields),
				XAddOptions.maxlen(properties.streamMaxLength()).approximateTrimming(true));
		if (id == null) {
			throw new IllegalStateException("XADD returned no id for " + stream.key());
		}
	}
}
