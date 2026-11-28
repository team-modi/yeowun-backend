package modi.backend.ingestion.domain.deadletter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.messaging.OutboxAppender;

/** 처리 불가 메시지를 DLQ로 보내고, 온 것을 보관하고, 닫는다. 트랜잭션은 열지 않는다(MANDATORY). */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class DeadLetterService {

	private final DeadLetterRepository repository;
	private final OutboxAppender outbox;

	/** DLQ로 보낸다(outbox를 거친다). */
	public void send(DeadLetterMessage message) {
		String aggregateId = message.externalId() == null ? message.sourceQueue() : message.externalId();
		outbox.append(IngestionQueues.DEAD_LETTERS, aggregateId, message.toFields());
	}

	/** DLQ에서 온 메시지를 보관한다. 같은 이벤트가 다시 왔으면 false. */
	public boolean keep(String eventId, DeadLetterMessage message, LocalDateTime now) {
		return repository.saveIfNew(DeadLetter.open(eventId, message, now));
	}

	/** 열려 있을 때만 닫고 true. */
	public boolean close(long id, LocalDateTime now) {
		return repository.close(id, now);
	}

	@Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
	public Optional<DeadLetter> find(long id) {
		return repository.findById(id);
	}

	@Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
	public List<DeadLetter> findByStatus(DeadLetterStatus status, int page, int size) {
		return repository.findByStatus(status, page, size);
	}

	@Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
	public long count(DeadLetterStatus status) {
		return repository.count(status);
	}
}
