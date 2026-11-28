package modi.backend.ingestion.messaging.infra;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.messaging.OutboxMessage;
import modi.backend.ingestion.messaging.OutboxRepository;

@Repository
@RequiredArgsConstructor
public class OutboxRepositoryImpl implements OutboxRepository {

	private final OutboxJpaRepository jpaRepository;

	@Override
	public OutboxMessage save(OutboxMessage message) {
		return jpaRepository.save(message);
	}

	@Override
	public List<OutboxMessage> claimPending(int limit) {
		return jpaRepository.claimPending(limit);
	}

	@Override
	public int deleteSentBefore(LocalDateTime cutoff, int limit) {
		return jpaRepository.deleteSentBefore(cutoff, limit);
	}
}
