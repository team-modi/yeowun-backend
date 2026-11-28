package modi.backend.ingestion.messaging;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * outbox PENDING 행을 스트림으로 보낸다.
 *
 * <ul>
 *   <li>SKIP LOCKED로 묶음 선점해 앱 두 대가 같은 행을 보내지 않는다</li>
 *   <li>XADD 뒤 SENT 표시 전에 죽으면 같은 메시지가 두 번 나간다. 받는 쪽이 멱등으로 흡수한다</li>
 *   <li>중간에 발행이 실패해도 앞에서 보낸 것은 SENT로 남긴다. 묶음 전체를 롤백하면 이미 나간 것까지 모두 다시 나간다</li>
 *   <li>묶음 크기, 발행 타임아웃, 묶음 기한으로 커넥션을 쥐는 시간을 제한한다. 남은 것은 다음 바퀴에 보낸다</li>
 *   <li>READ COMMITTED로 선점한다. REPEATABLE READ면 선점 조회가 마지막 PENDING 뒤 간격까지 잠가,
 *       XADD를 기다리는 동안 다른 트랜잭션의 outbox INSERT(새 PENDING은 바로 그 간격에 들어감)가 전부 막힌다</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxRelay {

	private final OutboxRepository outboxRepository;
	private final StreamPublisher publisher;
	private final MessagingProperties properties;
	private final Clock clock;

	/** 한 묶음을 보내고 보낸 수를 돌려준다. 0이면 보낼 것이 없거나, 다른 릴레이가 다 잡았거나, 큐에 닿지 않는다. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public int relay(int batchSize) {
		List<OutboxMessage> claimed = outboxRepository.claimPending(batchSize);
		LocalDateTime now = LocalDateTime.now(clock);
		long startedAt = System.nanoTime();
		int sent = 0;
		for (OutboxMessage message : claimed) {
			if (System.nanoTime() - startedAt >= properties.relay().batchDeadline().toNanos()) {
				log.info("묶음 기한을 넘겨 남은 메시지는 다음에 보냅니다. sent={} claimed={}", sent, claimed.size());
				break;
			}
			try {
				publish(message);
			} catch (DataAccessResourceFailureException | QueryTimeoutException unreachable) {
				log.warn("큐에 닿지 않아 남은 메시지는 다음에 보냅니다. sent={} claimed={}", sent, claimed.size(), unreachable);
				break;
			} catch (RuntimeException rejected) {
				// 이 메시지만 보내지 못한다. 앞을 막지 않게 건너뛰고 다음 바퀴에 다시 시도한다.
				log.error("메시지를 발행하지 못했습니다. stream={} eventId={}", message.getStream().key(),
						message.getEventId(), rejected);
				continue;
			}
			message.markSent(now);
			sent++;
		}
		return sent;
	}

	@Transactional(isolation = Isolation.READ_COMMITTED)
	public int purgeSent(LocalDateTime cutoff, int batchSize) {
		return outboxRepository.deleteSentBefore(cutoff, batchSize);
	}

	private void publish(OutboxMessage message) {
		publisher.publish(message.getStream(), Map.of(
				"eventId", message.getEventId(),
				"aggregateId", message.getAggregateId(),
				"payload", message.getPayload()));
	}
}
