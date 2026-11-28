package modi.backend.ingestion.messaging;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * 메시지를 outbox에 쓴다. 호출자의 트랜잭션에 합류해야만 하고(MANDATORY), 혼자서는 쓰지 않는다.
 * 커밋 뒤 릴레이를 깨우도록 이벤트를 남긴다.
 */
@Component
@RequiredArgsConstructor
public class OutboxAppender {

	private final OutboxRepository outboxRepository;
	private final PayloadCodec codec;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	@Transactional(propagation = Propagation.MANDATORY)
	public String append(StreamName stream, String aggregateId, Map<String, String> fields) {
		OutboxMessage message = outboxRepository.save(
				OutboxMessage.pending(stream, aggregateId, codec.encode(fields), LocalDateTime.now(clock)));
		events.publishEvent(new OutboxAppended(stream));
		return message.getEventId();
	}

	/** 커밋 직후 릴레이를 깨우는 신호. 놓쳐도 주기 폴링이 줍는다. */
	public record OutboxAppended(StreamName stream) {
	}
}
