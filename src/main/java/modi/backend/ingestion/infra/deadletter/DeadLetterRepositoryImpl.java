package modi.backend.ingestion.infra.deadletter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.deadletter.DeadLetter;
import modi.backend.ingestion.domain.deadletter.DeadLetterRepository;
import modi.backend.ingestion.domain.deadletter.DeadLetterStatus;

/** 저장은 같은 이벤트가 있으면 아무것도 바꾸지 않는 upsert, 닫기는 조건부 UPDATE 한 문장이다. */
@Repository
@RequiredArgsConstructor
public class DeadLetterRepositoryImpl implements DeadLetterRepository {

	private final DeadLetterJpaRepository jpaRepository;

	@Override
	public boolean saveIfNew(DeadLetter deadLetter) {
		if (jpaRepository.existsByEventId(deadLetter.getEventId())) {
			return false;
		}
		jpaRepository.insertIfNew(deadLetter);
		return true;
	}

	@Override
	public Optional<DeadLetter> findById(long id) {
		return jpaRepository.findById(id);
	}

	@Override
	public List<DeadLetter> findByStatus(DeadLetterStatus status, int page, int size) {
		return jpaRepository.findByStatusOrderById(status, PageRequest.of(page, size));
	}

	@Override
	public long count(DeadLetterStatus status) {
		return jpaRepository.countByStatus(status);
	}

	@Override
	public boolean close(long id, LocalDateTime now) {
		return jpaRepository.close(id, now) == 1;
	}
}
