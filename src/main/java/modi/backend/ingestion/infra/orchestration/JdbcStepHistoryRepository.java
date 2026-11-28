package modi.backend.ingestion.infra.orchestration;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.orchestration.StepHistoryRepository;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.StepTransitioned;
import modi.backend.ingestion.domain.step.StepType;

@Repository
@RequiredArgsConstructor
public class JdbcStepHistoryRepository implements StepHistoryRepository {

	private final JdbcTemplate jdbc;

	@Override
	public void saveAll(List<StepTransitioned> transitions) {
		if (transitions.isEmpty()) {
			return;
		}
		jdbc.batchUpdate("insert into ingestion_step_history (external_id, step_type, attempt_no, from_status, to_status, "
				+ "reason, occurred_at) values (?, ?, ?, ?, ?, ?, ?)", transitions, transitions.size(),
				(statement, transition) -> {
					statement.setString(1, transition.externalId());
					statement.setString(2, transition.stepType().name());
					statement.setInt(3, transition.attemptNo());
					statement.setString(4, transition.from().name());
					statement.setString(5, transition.to().name());
					statement.setString(6, transition.reason());
					statement.setObject(7, transition.occurredAt());
				});
	}

	@Override
	public List<StepTransitioned> findByExternalId(String externalId) {
		return jdbc.query("select * from ingestion_step_history where external_id = ? order by id",
				(rs, row) -> new StepTransitioned(rs.getString("external_id"), StepType.valueOf(rs.getString("step_type")),
						rs.getInt("attempt_no"), StepStatus.valueOf(rs.getString("from_status")),
						StepStatus.valueOf(rs.getString("to_status")), rs.getString("reason"),
						rs.getObject("occurred_at", LocalDateTime.class)), externalId);
	}
}
