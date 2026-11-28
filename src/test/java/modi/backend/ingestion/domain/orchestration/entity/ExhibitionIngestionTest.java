package modi.backend.ingestion.domain.orchestration.entity;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import modi.backend.ingestion.domain.orchestration.DispatchCapacity;
import modi.backend.ingestion.domain.orchestration.IngestionDecision;
import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.RetryBackoff;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;

/** 애그리거트 규칙만 DB 없이 시험한다. 남은 자리는 값으로 넘기므로 다른 전시를 몰라도 된다. */
class ExhibitionIngestionTest {

	private static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 20, 12, 0);
	private static final DispatchCapacity PLENTY = capacity(100);

	@Test
	void reorderedDefinition_runsInNewOrder_withoutTouchingTheAggregate() {
		// 정의만 바꿨다: GENRE_CLASSIFICATION → DETAIL_COLLECTION → NORMALIZATION. 애그리거트 코드는 그대로다.
		IngestionFlow sequential = new IngestionFlow(List.of(
				new IngestionFlow.Step(GENRE_CLASSIFICATION, Set.of()),
				new IngestionFlow.Step(DETAIL_COLLECTION, Set.of(GENRE_CLASSIFICATION)),
				new IngestionFlow.Step(NORMALIZATION, Set.of(DETAIL_COLLECTION))));
		IngestionPolicy policy = policy(sequential);
		ExhibitionIngestion ingestion = ExhibitionIngestion.create("A1", sequential, T0);

		assertThat(steps(ingestion.dispatchFirstSteps(policy, PLENTY, T0))).containsExactly(GENRE_CLASSIFICATION);
		assertThat(steps(ingestion.receive(success(GENRE_CLASSIFICATION), policy, PLENTY, T0))).containsExactly(DETAIL_COLLECTION);
		assertThat(steps(ingestion.receive(success(DETAIL_COLLECTION), policy, PLENTY, T0))).containsExactly(NORMALIZATION);
		IngestionDecision last = ingestion.receive(success(NORMALIZATION), policy, PLENTY, T0);
		assertThat(last.commands()).isEmpty();
		assertThat(last.completed()).isTrue();
	}

	@Test
	void joinStep_isDispatchedOnce_andRepeatedResultsChangeNothing() {
		// 입구가 둘(DETAIL_COLLECTION, GENRE_CLASSIFICATION)이고 NORMALIZE가 둘을 기다리는 정의. 지금 정의는 한 줄이지만 합류도 정의만으로 된다.
		IngestionFlow joined = new IngestionFlow(List.of(
				new IngestionFlow.Step(DETAIL_COLLECTION, Set.of()),
				new IngestionFlow.Step(GENRE_CLASSIFICATION, Set.of()),
				new IngestionFlow.Step(NORMALIZATION, Set.of(DETAIL_COLLECTION, GENRE_CLASSIFICATION))));
		IngestionPolicy policy = policy(joined);
		ExhibitionIngestion ingestion = ExhibitionIngestion.create("A1", joined, T0);

		assertThat(steps(ingestion.dispatchFirstSteps(policy, PLENTY, T0))).containsExactly(DETAIL_COLLECTION, GENRE_CLASSIFICATION);
		assertThat(ingestion.receive(success(DETAIL_COLLECTION), policy, PLENTY, T0).commands()).isEmpty();
		assertThat(ingestion.receive(success(DETAIL_COLLECTION), policy, PLENTY, T0)).isEqualTo(IngestionDecision.NONE);
		assertThat(steps(ingestion.receive(success(GENRE_CLASSIFICATION), policy, PLENTY, T0))).containsExactly(NORMALIZATION);
		assertThat(ingestion.receive(success(GENRE_CLASSIFICATION), policy, PLENTY, T0)).isEqualTo(IngestionDecision.NONE);
	}

	@Test
	void completedFact_isEmittedOnlyWhenLastStepTurnsDone() {
		IngestionPolicy policy = policy(IngestionFlow.STANDARD);
		ExhibitionIngestion ingestion = started(policy);
		ingestion.receive(success(DETAIL_COLLECTION), policy, PLENTY, T0);
		ingestion.receive(success(GENRE_CLASSIFICATION), policy, PLENTY, T0);
		ingestion.receive(success(HOURS_COLLECTION), policy, PLENTY, T0);

		assertThat(ingestion.receive(success(NORMALIZATION), policy, PLENTY, T0).completed()).isTrue();
		assertThat(ingestion.receive(success(NORMALIZATION), policy, PLENTY, T0).completed()).isFalse();
	}

	@Test
	void withoutRoom_stepAwaitsCapacity_andDispatchedWhenRoomAppears() {
		IngestionPolicy policy = policy(IngestionFlow.STANDARD);
		ExhibitionIngestion ingestion = started(policy);
		Map<StepType, Long> noGenreRoom = new EnumMap<>(StepType.class);
		noGenreRoom.put(GENRE_CLASSIFICATION, 0L);
		noGenreRoom.put(HOURS_COLLECTION, 100L);

		assertThat(steps(ingestion.receive(success(DETAIL_COLLECTION), policy, new DispatchCapacity(noGenreRoom), T0)))
				.containsExactly(HOURS_COLLECTION);
		assertThat(statusOf(ingestion, GENRE_CLASSIFICATION)).isEqualTo(StepStatus.PENDING);

		assertThat(steps(ingestion.redispatchOverdueSteps(policy, PLENTY, T0.plusSeconds(1)))).containsExactly(GENRE_CLASSIFICATION);
	}

	@Test
	void failureFromBeforeResume_isIgnored_andAttemptNoNeverGoesBack() {
		IngestionPolicy policy = policy(IngestionFlow.STANDARD);
		ExhibitionIngestion ingestion = started(policy);
		ingestion.receive(failure(DETAIL_COLLECTION, 1, StepFailure.permanent("400")), policy, PLENTY, T0);
		assertThat(statusOf(ingestion, DETAIL_COLLECTION)).isEqualTo(StepStatus.HALTED);

		List<StepCommand> retried = ingestion.resumeFrom(DETAIL_COLLECTION, policy, PLENTY, T0).commands();
		assertThat(retried).singleElement().satisfies(command -> assertThat(command.attemptNo()).isEqualTo(2));

		assertThat(ingestion.receive(failure(DETAIL_COLLECTION, 1, StepFailure.permanent("old 400")), policy, PLENTY, T0))
				.isEqualTo(IngestionDecision.NONE);
		assertThat(statusOf(ingestion, DETAIL_COLLECTION)).isEqualTo(StepStatus.DISPATCHED);
	}

	@Test
	void timeout_redispatchesWithNextNumber() {
		IngestionPolicy policy = policy(IngestionFlow.STANDARD);
		ExhibitionIngestion ingestion = started(policy);

		List<StepCommand> commands = ingestion.redispatchOverdueSteps(policy, PLENTY, T0.plusSeconds(30)).commands();

		assertThat(commands).singleElement().satisfies(command -> {
			assertThat(command.stepType()).isEqualTo(DETAIL_COLLECTION);
			assertThat(command.attemptNo()).isEqualTo(2);
		});
	}

	private static ExhibitionIngestion started(IngestionPolicy policy) {
		ExhibitionIngestion ingestion = ExhibitionIngestion.create("A1", policy.flow(), T0);
		assertThat(steps(ingestion.dispatchFirstSteps(policy, PLENTY, T0))).containsExactly(DETAIL_COLLECTION);
		return ingestion;
	}

	private static IngestionPolicy policy(IngestionFlow flow) {
		Map<StepType, StepPolicy> policies = new EnumMap<>(StepType.class);
		for (StepType step : StepType.values()) {
			policies.put(step, new StepPolicy(50, Duration.ofSeconds(30), Duration.ofSeconds(1), 3, 50));
		}
		return new IngestionPolicy(flow, policies,
				new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(10), 0.0, Duration.ofSeconds(60)));
	}

	private static DispatchCapacity capacity(long room) {
		Map<StepType, Long> rooms = new EnumMap<>(StepType.class);
		for (StepType step : StepType.values()) {
			rooms.put(step, room);
		}
		return new DispatchCapacity(rooms);
	}

	private static StepResult success(StepType step) {
		return new StepResult("A1", step, 1, null);
	}

	private static StepResult failure(StepType step, int attemptNo, StepFailure failure) {
		return new StepResult("A1", step, attemptNo, failure);
	}

	private static List<StepType> steps(IngestionDecision output) {
		return output.commands().stream().map(StepCommand::stepType).toList();
	}

	private static StepStatus statusOf(ExhibitionIngestion ingestion, StepType step) {
		return ingestion.steps().stream().filter(row -> row.getStepType() == step).findFirst().orElseThrow().getStatus();
	}
}
