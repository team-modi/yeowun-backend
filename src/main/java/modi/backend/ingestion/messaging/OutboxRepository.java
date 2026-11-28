package modi.backend.ingestion.messaging;

import java.time.LocalDateTime;
import java.util.List;

/** outbox 영속화 포트(도메인 소유, 구현은 infra). */
public interface OutboxRepository {

	OutboxMessage save(OutboxMessage message);

	/** PENDING 행을 오래된 순으로 잠가 가져온다. 다른 릴레이가 잠근 행은 건너뛴다(SKIP LOCKED). */
	List<OutboxMessage> claimPending(int limit);

	/** 보존 기간이 지난 SENT 행을 지운다. 지운 수를 돌려준다. */
	int deleteSentBefore(LocalDateTime cutoff, int limit);
}
