package modi.backend.ingestion.domain.deadletter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 처리 불가 메시지 저장소. */
public interface DeadLetterRepository {

	/** 같은 이벤트가 이미 있으면 저장하지 않고 false. */
	boolean saveIfNew(DeadLetter deadLetter);

	Optional<DeadLetter> findById(long id);

	/** 상태별 목록(오래된 순). page는 0부터. */
	List<DeadLetter> findByStatus(DeadLetterStatus status, int page, int size);

	long count(DeadLetterStatus status);

	/** 열려 있을 때만 닫는다. 이 호출이 닫았으면 true(두 사람이 함께 눌러도 하나만 true). */
	boolean close(long id, LocalDateTime now);
}
