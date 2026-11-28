package modi.backend.ingestion.support;

import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.interfaces.delivery.DeadLetterConsumer;
import modi.backend.ingestion.interfaces.delivery.StepCommandConsumer;
import modi.backend.ingestion.interfaces.delivery.StepResultConsumer;
import modi.backend.ingestion.messaging.OutboxRelay;
import modi.backend.ingestion.messaging.StreamName;

/**
 * 배달 루프 대신 테스트가 한 바퀴씩 민다: 릴레이 → 명령 소비 → 릴레이 → 결과 소비 → 알림 → 시간 점검.
 * 두 바퀴 연속 아무것도 읽거나 보내지 않으면 멈춘다. 이름(prefix)이 다른 드라이버 둘을 스레드로 돌리면
 * 앱 두 대가 같은 DB와 Redis를 나눠 쓰는 상황이 된다.
 */
public class IngestionDriver {

	private static final int MAX_ROUNDS = 20_000;

	private final String prefix;
	private final OutboxRelay relay;
	private final StepCommandConsumer commandConsumer;
	private final StepResultConsumer resultConsumer;
	private final DeadLetterConsumer deadLetterConsumer;
	private final OrchestrationFacade orchestrator;

	public IngestionDriver(String prefix, OutboxRelay relay, StepCommandConsumer commandConsumer,
			StepResultConsumer resultConsumer, DeadLetterConsumer deadLetterConsumer,
			OrchestrationFacade orchestrator) {
		this.prefix = prefix;
		this.relay = relay;
		this.commandConsumer = commandConsumer;
		this.resultConsumer = resultConsumer;
		this.deadLetterConsumer = deadLetterConsumer;
		this.orchestrator = orchestrator;
	}

	/** 이름(prefix)이 다른 드라이버. 같은 DB와 Redis를 나눠 쓰는 다른 서버 역할을 한다. */
	public IngestionDriver named(String otherPrefix) {
		return new IngestionDriver(otherPrefix, relay, commandConsumer, resultConsumer, deadLetterConsumer, orchestrator);
	}

	/** 조용해질 때까지 돌린 바퀴 수. */
	public int runUntilQuiet() {
		int quiet = 0;
		int rounds = 0;
		while (quiet < 2) {
			if (++rounds > MAX_ROUNDS) {
				throw new IllegalStateException("pipeline did not settle");
			}
			int progress = relay.relay(500);
			for (StepType step : StepType.values()) {
				progress += commandConsumer.pollOnce(IngestionQueues.commandOf(step), prefix + "-w-" + step, null);
			}
			progress += relay.relay(500);
			progress += resultConsumer.pollOnce(prefix + "-r", null);
			progress += deadLetterConsumer.pollOnce(prefix + "-d", null);
			orchestrator.redispatchOverdueSteps();
			quiet = progress == 0 ? quiet + 1 : 0;
		}
		return rounds;
	}
}
