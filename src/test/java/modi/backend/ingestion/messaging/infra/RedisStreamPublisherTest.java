package modi.backend.ingestion.messaging.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;

import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/** 발행은 스트림 길이를 상한 근처로 묶는다. 지우지 못한 메시지가 쌓여도 Redis 메모리가 끝없이 늘지 않게. */
class RedisStreamPublisherTest extends IngestionIntegrationTest {

	private static final StreamName STREAM = new StreamName("collect.test.maxlen");

	@Autowired
	MessagingProperties messagingProperties;

	@Test
	void publish_trimsOldestRecords_nearTheMaxLength_andKeepsTheNewest() {
		RedisStreamPublisher publisher = new RedisStreamPublisher(redis, withMaxLength(100));

		for (int i = 0; i < 1000; i++) {
			publisher.publish(STREAM, Map.of("eventId", "e" + i, "aggregateId", "A" + i, "payload", "{}"));
		}

		// MAXLEN ~ 는 노드 단위로 자르므로 정확히 100이 아니라 100 이상, 노드 한두 개 분량 안이다
		Long length = redis.opsForStream().size(STREAM.key());
		assertThat(length).isBetween(100L, 200L);
		List<MapRecord<String, Object, Object>> newest = redis.opsForStream()
				.reverseRange(STREAM.key(), Range.unbounded(), Limit.limit().count(1));
		assertThat(newest.getFirst().getValue().get("eventId")).isEqualTo("e999");
	}

	@Test
	void streamMaxLength_defaultsToTenThousand_andIsSetInApplicationYaml() {
		assertThat(new MessagingProperties(true, "t", null, null, null, 0, null, 0).streamMaxLength())
				.isEqualTo(10_000);
		assertThat(messagingProperties.streamMaxLength()).isEqualTo(10_000);
	}

	private MessagingProperties withMaxLength(long maxLength) {
		return new MessagingProperties(false, "test", null, null, null, 0, null, maxLength);
	}
}
