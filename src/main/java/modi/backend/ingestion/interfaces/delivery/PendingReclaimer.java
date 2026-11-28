package modi.backend.ingestion.interfaces.delivery;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.application.DeadLetterFacade;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamMessage;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * 처리하다 종료된 컨슈머의 미확인 메시지를 넘겨받는다. 전달 횟수가 상한을 넘긴 메시지는 처리하지 않고 DLQ로 옮긴다.
 *
 * <p>해석 못 하는 메시지를 처음부터 옮기지 않는 이유: 순차 배포 중에는 새 버전 서버가 해석할 수 있다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PendingReclaimer {

	private final StreamReader reader;
	private final DeadLetterFacade deadLetters;
	private final MessagingProperties properties;

	/** 넘겨받아 처리할 메시지. DLQ로 옮긴 것은 빠진다. */
	public List<StreamMessage> reclaim(StreamName stream, StreamGroup group, String consumer, Duration minIdle,
			int count) {
		List<StreamMessage> toHandle = new ArrayList<>();
		for (StreamMessage message : reader.claimIdle(stream, group, consumer, minIdle, count)) {
			if (message.deliveredMoreThan(properties.maxDeliveries())) {
				moveToDeadLetter(message, group);
			} else {
				toHandle.add(message);
			}
		}
		if (!toHandle.isEmpty()) {
			log.info("미확인 메시지를 넘겨받았습니다. stream={} count={}", stream.key(), toHandle.size());
		}
		return toHandle;
	}

	private void moveToDeadLetter(StreamMessage message, StreamGroup group) {
		String reason = message.isDecoded()
				? "DELIVERED_MORE_THAN_" + properties.maxDeliveries()
				: "UNDECODABLE: " + message.decodeError();
		deadLetters.moveToDeadLetter(message, reason);
		reader.ack(message.stream(), group, message.recordId());
		log.warn("처리하지 못한 메시지를 DLQ로 옮겼습니다. stream={} externalId={} reason={}", message.stream().key(),
				message.aggregateId(), reason);
	}
}
