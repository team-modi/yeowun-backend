package modi.backend.ingestion.messaging.infra;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.messaging.PayloadCodec;
import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamMessage;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * 소비 포트의 Redis Streams 어댑터.
 * Redis가 데이터 없이 재시작돼 그룹이 사라지면(NOGROUP) 그 자리에서 그룹을 다시 만들고 한 번 더 시도한다.
 * 그룹은 처음(0)부터 읽게 만들어, 그 사이 릴레이가 그룹 없는 스트림에 넣은 레코드도 놓치지 않는다.
 */
@Component
@RequiredArgsConstructor
public class RedisStreamReader implements StreamReader {

	private final StringRedisTemplate redisTemplate;
	private final PayloadCodec codec;

	@Override
	public void ensureGroup(StreamName stream, StreamGroup group) {
		try {
			redisTemplate.execute(connection -> {
				connection.streamCommands().xGroupCreate(stream.key().getBytes(), group.key(), ReadOffset.from("0"),
						true);
				return null;
			}, true);
		} catch (RedisSystemException alreadyExists) {
			if (!String.valueOf(alreadyExists.getMostSpecificCause().getMessage()).contains("BUSYGROUP")) {
				throw alreadyExists;
			}
		}
	}

	@Override
	@SuppressWarnings("unchecked")
	public List<StreamMessage> read(StreamName stream, StreamGroup group, String consumer, int count,
			Duration block) {
		StreamReadOptions options = StreamReadOptions.empty().count(count);
		if (block != null) {
			options = options.block(block);
		}
		StreamReadOptions readOptions = options;
		List<MapRecord<String, Object, Object>> records = withGroup(stream, group,
				() -> ops().read(Consumer.from(group.key(), consumer), readOptions,
						StreamOffset.create(stream.key(), ReadOffset.lastConsumed())));
		return toMessages(stream, records, recordId -> 1L);
	}

	@Override
	public void ack(StreamName stream, StreamGroup group, String recordId) {
		ops().acknowledge(stream.key(), group.key(), recordId);
		// 큐마다 그룹이 하나라 확인한 레코드를 더 읽을 곳이 없다. 길이로 자르면 아직 읽지 않은 메시지까지 지워진다.
		ops().delete(stream.key(), recordId);
	}

	@Override
	public List<StreamMessage> claimIdle(StreamName stream, StreamGroup group, String consumer, Duration minIdle,
			int count) {
		// 오래 확인되지 않은 것만 고른다. 앞쪽 몇 건을 무조건 고르면 방금 넘겨받은 메시지들이 앞을 막아 뒤를 못 본다.
		PendingMessages pending = withGroup(stream, group,
				() -> ops().pending(stream.key(), group.key(), Range.unbounded(), count, minIdle));
		if (pending == null || pending.isEmpty()) {
			return List.of();
		}
		Map<String, Long> deliveries = pending.stream()
				.collect(Collectors.toMap(PendingMessage::getIdAsString, PendingMessage::getTotalDeliveryCount));
		List<MapRecord<String, Object, Object>> claimed = withGroup(stream, group, () -> ops().claim(stream.key(),
				group.key(), consumer, minIdle,
				deliveries.keySet().stream().map(RecordId::of).toArray(RecordId[]::new)));
		// 넘겨받는 것(XCLAIM)도 전달 한 번이다.
		return toMessages(stream, claimed, recordId -> deliveries.getOrDefault(recordId, 0L) + 1);
	}

	@Override
	public long pendingCount(StreamName stream, StreamGroup group) {
		PendingMessagesSummary summary = withGroup(stream, group, () -> ops().pending(stream.key(), group.key()));
		return summary == null ? 0 : summary.getTotalPendingMessages();
	}

	private <T> T withGroup(StreamName stream, StreamGroup group, Supplier<T> operation) {
		try {
			return operation.get();
		} catch (RedisSystemException failure) {
			if (!String.valueOf(failure.getMostSpecificCause().getMessage()).contains("NOGROUP")) {
				throw failure;
			}
			ensureGroup(stream, group);
			return operation.get();
		}
	}

	private List<StreamMessage> toMessages(StreamName stream, List<MapRecord<String, Object, Object>> records,
			ToLongFunction<String> deliveryCountOf) {
		if (records == null) {
			return List.of();
		}
		return records.stream()
				.map(record -> toMessage(stream, record, deliveryCountOf.applyAsLong(record.getId().getValue())))
				.toList();
	}

	/** 레코드마다 따로 푼다. 한 건을 풀지 못해도 같은 묶음의 나머지는 처리할 수 있어야 한다. */
	private StreamMessage toMessage(StreamName stream, MapRecord<String, Object, Object> record, long deliveryCount) {
		Map<Object, Object> value = record.getValue();
		String payload = (String) value.get("payload");
		Map<String, String> fields = Map.of();
		String decodeError = null;
		try {
			fields = payload == null ? Map.of() : codec.decode(payload);
		} catch (RuntimeException undecodable) {
			decodeError = String.valueOf(undecodable.getMessage()).lines().findFirst().orElse("unknown");
		}
		return new StreamMessage(stream, record.getId().getValue(), (String) value.get("eventId"),
				(String) value.get("aggregateId"), fields, payload, decodeError, deliveryCount);
	}

	private StreamOperations<String, Object, Object> ops() {
		return redisTemplate.opsForStream();
	}
}
