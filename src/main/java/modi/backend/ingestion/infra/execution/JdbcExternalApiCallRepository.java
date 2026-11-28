package modi.backend.ingestion.infra.execution;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.execution.ExternalApiCallRepository;
import modi.backend.ingestion.domain.step.StepCommand;

/** 외부 API 요청 기록을 JDBC로 쓴다. 쓰기마다 짧은 트랜잭션으로 바로 커밋하고, 외부 API를 기다리는 동안 커넥션을 쥐지 않는다. */
@Repository
@RequiredArgsConstructor
public class JdbcExternalApiCallRepository implements ExternalApiCallRepository {

	private static final int REASON_LENGTH = 500;

	private final JdbcTemplate jdbc;

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public long recordRequest(String messageId, String api, StepCommand command, LocalDateTime now) {
		KeyHolder key = new GeneratedKeyHolder();
		jdbc.update(connection -> {
			PreparedStatement insert = connection.prepareStatement("insert into external_api_request (message_id, api, "
					+ "external_id, step_type, attempt_no, requested_at) values (?, ?, ?, ?, ?, ?)",
					Statement.RETURN_GENERATED_KEYS);
			insert.setString(1, messageId);
			insert.setString(2, api);
			insert.setString(3, command.externalId());
			insert.setString(4, command.stepType().name());
			insert.setInt(5, command.attemptNo());
			insert.setTimestamp(6, Timestamp.valueOf(now));
			return insert;
		}, key);
		return key.getKey().longValue();
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void recordSuccess(long callId, LocalDateTime now) {
		jdbc.update("update external_api_request set result = 'SUCCEEDED', responded_at = ? where id = ?", now, callId);
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void recordFailure(long callId, String reason, LocalDateTime now) {
		jdbc.update("update external_api_request set result = 'FAILED', reason = ?, responded_at = ? where id = ?",
				truncate(reason), now, callId);
	}

	private static String truncate(String reason) {
		return reason == null || reason.length() <= REASON_LENGTH ? reason : reason.substring(0, REASON_LENGTH);
	}
}
