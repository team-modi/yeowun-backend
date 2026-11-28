package modi.backend.ingestion.infra.execution;

import java.time.LocalDateTime;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.execution.ProcessedMessageRepository;
import modi.backend.ingestion.domain.step.StepCommand;

/**
 * 처리 이력을 JDBC로 쓴다. 같은 메시지를 든 다른 워커가 먼저 남겼으면 그 트랜잭션이 끝날 때까지 기다렸다가 UNIQUE 위반을 받는다.
 * 위반은 이 INSERT 한 문장만 되돌리고 호출자의 트랜잭션은 그대로 두므로, 여기서 잡아 false로 돌려준다.
 */
@Repository
@RequiredArgsConstructor
public class JdbcProcessedMessageRepository implements ProcessedMessageRepository {

	private final JdbcTemplate jdbc;

	@Override
	public boolean exists(String messageId) {
		Integer count = jdbc.queryForObject("select count(*) from processed_message where message_id = ?",
				Integer.class, messageId);
		return count != null && count > 0;
	}

	@Override
	public boolean record(String messageId, StepCommand command, LocalDateTime now) {
		try {
			jdbc.update("insert into processed_message (message_id, external_id, step_type, attempt_no, processed_at) "
					+ "values (?, ?, ?, ?, ?)", messageId, command.externalId(), command.stepType().name(),
					command.attemptNo(), now);
			return true;
		} catch (DuplicateKeyException alreadyProcessed) {
			return false;
		}
	}
}
