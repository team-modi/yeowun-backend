package modi.backend.ingestion.application;

import java.time.Clock;
import java.time.LocalDateTime;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.ingestion.domain.orchestration.IngestionOrchestrator;
import modi.backend.ingestion.domain.orchestration.IngestionProperties;
import modi.backend.ingestion.domain.step.StepResult;

/**
 * 오케스트레이션 흐름: 결과 수신은 한 트랜잭션, 재지시는 후보를 고른 뒤 전시마다 한 트랜잭션.
 * 판단은 오케스트레이터와 애그리거트가 한다. 여기서는 서비스를 부르기 전에 아무것도 읽지 않는다(잠금이 첫 조회).
 *
 * <p>모두 READ COMMITTED다. REPEATABLE READ면 단계 행 잠금 조회가 다음 전시까지의 간격을 함께 잠가, 결과를 처리하는 동안
 * 그 사이에 들어갈 전시의 등록이 기다린다. 잠근 뒤의 판단은 모두 잠금 조회로 읽은 값이라 격리 수준을 낮춰도 같다.
 */
@Service
public class OrchestrationFacade {

	private final IngestionOrchestrator orchestrator;
	private final IngestionProperties properties;
	private final TransactionTemplate readCommittedTx;
	private final Clock clock;

	public OrchestrationFacade(IngestionOrchestrator orchestrator, IngestionProperties properties,
			PlatformTransactionManager transactionManager, Clock clock) {
		this.orchestrator = orchestrator;
		this.properties = properties;
		this.readCommittedTx = new TransactionTemplate(transactionManager);
		this.readCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
		this.clock = clock;
	}

	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void receiveResult(StepResult result) {
		orchestrator.receiveResult(result, LocalDateTime.now(clock));
	}

	/** 주기 실행 한 번: 기한이 지난 단계를 다시 지시한다. 잡아서 처리한 전시 수를 돌려준다. */
	public int redispatchOverdueSteps() {
		LocalDateTime now = LocalDateTime.now(clock);
		int handled = 0;
		for (String externalId : orchestrator.overdueExternalIds(now, properties.redispatch().batchSize())) {
			if (Boolean.TRUE.equals(readCommittedTx.execute(
					status -> orchestrator.redispatchOverdue(externalId, now)))) {
				handled++;
			}
		}
		return handled;
	}
}
