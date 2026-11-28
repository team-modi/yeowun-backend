package modi.backend.ingestion.interfaces.delivery;

import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.application.DeadLetterFacade;
import modi.backend.ingestion.domain.deadletter.DeadLetterKind;
import modi.backend.ingestion.domain.deadletter.DeadLetterMessage;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamMessage;
import modi.backend.ingestion.messaging.StreamReader;

/** DLQ를 읽어 보관한다. 여기서는 버리지 않는다: 풀지 못한 메시지도 원문 그대로 보관하고, 저장에 실패하면 다시 전달받는다. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeadLetterConsumer {

	private final StreamReader reader;
	private final DeadLetterFacade deadLetters;
	private final MessagingProperties properties;

	public int pollOnce(String consumer, Duration block) {
		return handle(reader.read(IngestionQueues.DEAD_LETTERS, IngestionQueues.DEAD_LETTER_KEEPER, consumer,
				properties.consumer().resultReadCount(), block));
	}

	public int reclaimOnce(String consumer, Duration minIdle) {
		return handle(reader.claimIdle(IngestionQueues.DEAD_LETTERS, IngestionQueues.DEAD_LETTER_KEEPER, consumer,
				minIdle, properties.consumer().resultReadCount()));
	}

	private int handle(List<StreamMessage> messages) {
		for (StreamMessage message : messages) {
			try {
				deadLetters.keep(eventIdOf(message), toDeadLetter(message));
				reader.ack(IngestionQueues.DEAD_LETTERS, IngestionQueues.DEAD_LETTER_KEEPER, message.recordId());
			} catch (RuntimeException failure) {
				log.warn("처리 불가 메시지를 보관하지 못해 확인하지 않습니다. externalId={}", message.aggregateId(), failure);
			}
		}
		return messages.size();
	}

	private static DeadLetterMessage toDeadLetter(StreamMessage message) {
		try {
			return DeadLetterMessage.from(message.fields());
		} catch (RuntimeException undecodable) {
			return new DeadLetterMessage(DeadLetterKind.MESSAGE, message.stream().key(), message.aggregateId(), null,
					"UNDECODABLE: " + undecodable.getMessage(), message.rawPayload());
		}
	}

	private static String eventIdOf(StreamMessage message) {
		return message.eventId() == null ? message.recordId() : message.eventId();
	}
}
