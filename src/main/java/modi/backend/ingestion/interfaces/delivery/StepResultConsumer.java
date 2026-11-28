package modi.backend.ingestion.interfaces.delivery;

import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepMessageMapper;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamMessage;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * 결과 보고를 읽어 오케스트레이터에 넘긴다. 처리하고 나서 확인한다.
 * 처리 중 종료되어 남은 보고는 {@link PendingReclaimer}로 넘겨받아 다시 처리한다. 처리가 멱등이다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StepResultConsumer {

	private final StreamReader reader;
	private final PendingReclaimer reclaimer;
	private final OrchestrationFacade orchestration;
	private final MessagingProperties properties;

	public int pollOnce(String consumer, Duration block) {
		return handle(reader.read(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR, consumer,
				properties.consumer().resultReadCount(), block));
	}

	public int reclaimOnce(String consumer, Duration minIdle) {
		return handle(reclaimer.reclaim(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR, consumer, minIdle,
				properties.consumer().resultReadCount()));
	}

	private int handle(List<StreamMessage> messages) {
		for (StreamMessage message : messages) {
			try {
				orchestration.receiveResult(StepMessageMapper.result(message.fields()));
				reader.ack(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR, message.recordId());
			} catch (RuntimeException failure) {
				log.warn("결과 보고를 처리하지 못해 확인하지 않습니다. externalId={} delivery={}", message.aggregateId(),
						message.deliveryCount(), failure);
			}
		}
		return messages.size();
	}
}
