package modi.backend.ingestion.interfaces.delivery;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.application.StepExecutionFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepMessageMapper;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.StreamMessage;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * 커맨드 큐를 읽어 워커에 넘긴다.
 * 예상 못 한 오류(해석 불가, 결과를 받기 전 워커 종료 포함)는 확인하지 않는다. 그 커맨드는 {@link PendingReclaimer}가 다른 컨슈머에게
 * 다시 전달하고, 그래도 안 되면 DLQ로 옮긴다. 큐에서 사라진 커맨드는 오케스트레이터의 재지시가 맡는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StepCommandConsumer {

	private final StreamReader reader;
	private final PendingReclaimer reclaimer;
	private final StepExecutionFacade execution;
	private final MessagingProperties properties;

	/** 한 번 읽어 처리한 레코드 수를 돌려준다. block이 null이면 기다리지 않는다. */
	public int pollOnce(StreamName stream, String consumer, Duration block) {
		return handle(stream, reader.read(stream, IngestionQueues.WORKERS, consumer,
				properties.consumer().commandReadCount(), block), () -> Lane.PRIMARY);
	}

	/**
	 * 허가 게이트에서 차선을 받은 뒤 커맨드 한 건만 읽어 그 차선으로 처리한다. 허가 한 장이 커맨드 한 건이다.
	 * 읽을 커맨드가 없으면 받은 허가는 쓰지 않고 버린다.
	 */
	public int pollOnce(StreamName stream, String consumer, Duration block, Lane lane) {
		return handle(stream, reader.read(stream, IngestionQueues.WORKERS, consumer, 1, block), () -> lane);
	}

	/** 처리하다 종료된 워커의 커맨드를 넘겨받아 처리한다. */
	public int reclaimOnce(StreamName stream, String consumer, Duration minIdle) {
		return reclaimOnce(stream, consumer, minIdle, () -> Lane.PRIMARY);
	}

	/** 넘겨받은 커맨드마다 laneOf로 허가를 받아 처리한다(넘겨받을 게 없으면 허가를 청하지 않는다). */
	public int reclaimOnce(StreamName stream, String consumer, Duration minIdle, Supplier<Lane> laneOf) {
		return handle(stream, reclaimer.reclaim(stream, IngestionQueues.WORKERS, consumer, minIdle,
				properties.consumer().commandReadCount()), laneOf);
	}

	private int handle(StreamName stream, List<StreamMessage> messages, Supplier<Lane> laneOf) {
		for (StreamMessage message : messages) {
			try {
				execution.execute(message.eventId(), StepMessageMapper.command(message.fields()), laneOf.get());
				reader.ack(stream, IngestionQueues.WORKERS, message.recordId());
			} catch (RuntimeException unexpected) {
				log.warn("커맨드를 처리하지 못해 확인하지 않습니다. stream={} externalId={} delivery={}", stream.key(),
						message.aggregateId(), message.deliveryCount(), unexpected);
			}
		}
		return messages.size();
	}
}
