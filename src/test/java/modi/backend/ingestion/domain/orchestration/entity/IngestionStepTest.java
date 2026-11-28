package modi.backend.ingestion.domain.orchestration.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDateTime;

import modi.backend.ingestion.domain.orchestration.ExpiryOutcome;
import modi.backend.ingestion.domain.orchestration.FailureOutcome;
import modi.backend.ingestion.domain.orchestration.RetryBackoff;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepType;
import org.junit.jupiter.api.Test;


class IngestionStepTest {

	private static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 20, 12, 0);
	private static final StepPolicy POLICY = new StepPolicy(50, Duration.ofSeconds(30), Duration.ofSeconds(1), 3, 50);
	private static final RetryBackoff NO_JITTER = new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(10), 0.0);
	private static final RetryBackoff HOLD_60S = new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(10), 0.0,
			Duration.ofSeconds(60));

	@Test
	void dispatch_raisesAttemptsAndAttemptNo_andSetsTimeout() {
		IngestionStep step = IngestionStep.pending("A1", StepType.GENRE_CLASSIFICATION, T0);

		StepCommand command = step.dispatch(T0, POLICY);

		assertThat(step.getStatus()).isEqualTo(StepStatus.DISPATCHED);
		assertThat(step.getAttemptCount()).isEqualTo(1);
		assertThat(step.getAttemptNo()).isEqualTo(1);
		assertThat(step.getNextCheckAt()).isEqualTo(T0.plusSeconds(30));
		assertThat(command).isEqualTo(new StepCommand("A1", StepType.GENRE_CLASSIFICATION, 1, T0.plusSeconds(30)));
	}

	@Test
	void dispatch_ofDoneStep_isRejected() {
		IngestionStep step = dispatched();
		step.complete(T0);
		assertThatThrownBy(() -> step.dispatch(T0, POLICY)).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void awaitCapacity_onlyFlagsPendingStep() {
		IngestionStep step = IngestionStep.pending("A1", StepType.NORMALIZATION, T0);
		step.awaitCapacity(T0);
		assertThat(step.isAwaitingCapacity()).isTrue();
		assertThat(step.getNextCheckAt()).isEqualTo(T0);
	}

	@Test
	void success_isAcceptedUnlessAlreadyDone_evenWhenDead() {
		IngestionStep step = dispatched();
		step.fail(1, StepFailure.permanent("bad"), T0, POLICY, NO_JITTER);
		assertThat(step.getStatus()).isEqualTo(StepStatus.HALTED);

		assertThat(step.complete(T0.plusSeconds(1))).isTrue();
		assertThat(step.getStatus()).isEqualTo(StepStatus.COMPLETED);
		assertThat(step.getNextCheckAt()).isNull();
		assertThat(step.getLastError()).isNull();

		assertThat(step.complete(T0.plusSeconds(2))).isFalse();
	}

	@Test
	void retryableFailure_belowLimit_waitsWithBackoff() {
		IngestionStep step = dispatched();

		FailureOutcome outcome = step.fail(1, StepFailure.retryable("503"), T0, POLICY, NO_JITTER);

		assertThat(outcome).isEqualTo(FailureOutcome.RETRY_SCHEDULED);
		assertThat(step.getStatus()).isEqualTo(StepStatus.RETRY_WAITING);
		assertThat(step.getNextCheckAt()).isEqualTo(T0.plusSeconds(5));
		assertThat(step.getLastError()).isEqualTo("503");
	}

	@Test
	void retryableFailure_atLimit_isHalted() {
		IngestionStep step = IngestionStep.pending("A1", StepType.GENRE_CLASSIFICATION, T0);
		for (int attempt = 1; attempt <= 3; attempt++) {
			step.dispatch(T0, POLICY);
			FailureOutcome outcome = step.fail(attempt, StepFailure.retryable("503"), T0, POLICY, NO_JITTER);
			assertThat(outcome).isEqualTo(attempt < 3 ? FailureOutcome.RETRY_SCHEDULED : FailureOutcome.HALTED);
		}
		assertThat(step.getStatus()).isEqualTo(StepStatus.HALTED);
	}

	@Test
	void heldFailure_givesTheAttemptBack_andWaitsForTheOpenDuration() {
		// 회로가 열려 외부 API를 부르지 못한 지시는 시도 횟수에 넣지 않고 열림 시간 뒤에 다시 지시한다. 시도 번호는 지시마다 올라간다
		IngestionStep step = dispatched();

		FailureOutcome outcome = step.fail(1, StepFailure.held("detail CIRCUIT_OPEN"), T0, POLICY, HOLD_60S);

		assertThat(outcome).isEqualTo(FailureOutcome.RETRY_SCHEDULED);
		assertThat(step.getStatus()).isEqualTo(StepStatus.RETRY_WAITING);
		assertThat(step.getAttemptCount()).isZero();
		assertThat(step.getNextCheckAt()).isEqualTo(T0.plusSeconds(60));
		assertThat(step.getLastError()).isEqualTo("detail CIRCUIT_OPEN");
		step.dispatch(T0.plusSeconds(60), POLICY);
		assertThat(step.getAttemptNo()).isEqualTo(2);
		assertThat(step.getAttemptCount()).isEqualTo(1);
	}

	@Test
	void heldFailures_doNotUseUpAttempts() {
		IngestionStep step = IngestionStep.pending("A1", StepType.DETAIL_COLLECTION, T0);
		for (int attempt = 1; attempt <= 5; attempt++) {
			step.dispatch(T0, POLICY);
			assertThat(step.fail(attempt, StepFailure.held("detail CIRCUIT_OPEN"), T0, POLICY, HOLD_60S))
					.isEqualTo(FailureOutcome.RETRY_SCHEDULED);
		}
		step.dispatch(T0, POLICY);

		assertThat(step.fail(6, StepFailure.retryable("503"), T0, POLICY, HOLD_60S))
				.as("보류한 5번은 세지 않아 상한 3번 중 1번째 실패다").isEqualTo(FailureOutcome.RETRY_SCHEDULED);
		assertThat(step.getAttemptCount()).isEqualTo(1);
		assertThat(step.getAttemptNo()).isEqualTo(6);
	}

	@Test
	void nonRetryableFailure_isHaltedAtOnce() {
		IngestionStep step = dispatched();
		assertThat(step.fail(1, StepFailure.permanent("TITLE_BLANK"), T0, POLICY, NO_JITTER)).isEqualTo(FailureOutcome.HALTED);
		assertThat(step.getLastError()).isEqualTo("TITLE_BLANK");
	}

	@Test
	void failureOfOtherDispatch_isIgnored() {
		IngestionStep step = dispatched();
		step.dispatch(T0.plusSeconds(30), POLICY);

		assertThat(step.fail(1, StepFailure.permanent("late"), T0, POLICY, NO_JITTER)).isEqualTo(FailureOutcome.IGNORED);
		assertThat(step.getStatus()).isEqualTo(StepStatus.DISPATCHED);
	}

	@Test
	void failureWhileNotDispatched_isIgnored() {
		IngestionStep step = dispatched();
		step.fail(1, StepFailure.retryable("503"), T0, POLICY, NO_JITTER);
		assertThat(step.fail(1, StepFailure.retryable("dup"), T0, POLICY, NO_JITTER)).isEqualTo(FailureOutcome.IGNORED);
		assertThat(step.getLastError()).isEqualTo("503");
	}

	@Test
	void timeout_belowLimit_redispatches_atLimit_isHalted() {
		IngestionStep step = dispatched();
		assertThat(step.isOverdue(T0.plusSeconds(29))).isFalse();
		assertThat(step.isOverdue(T0.plusSeconds(30))).isTrue();
		assertThat(step.expire(T0.plusSeconds(30), POLICY)).isEqualTo(ExpiryOutcome.REDISPATCH);

		step.dispatch(T0.plusSeconds(30), POLICY);
		step.dispatch(T0.plusSeconds(60), POLICY);
		assertThat(step.expire(T0.plusSeconds(90), POLICY)).isEqualTo(ExpiryOutcome.HALTED);
		assertThat(step.getStatus()).isEqualTo(StepStatus.HALTED);
		assertThat(step.getLastError()).isEqualTo("TIMEOUT");
		assertThat(step.getNextCheckAt()).isNull();
	}

	@Test
	void resume_zeroesAttempts_butKeepsAttemptNo() {
		IngestionStep step = dispatched();
		step.fail(1, StepFailure.permanent("bad"), T0, POLICY, NO_JITTER);

		step.resume(T0);
		StepCommand command = step.dispatch(T0, POLICY);

		assertThat(step.getAttemptCount()).isEqualTo(1);
		assertThat(command.attemptNo()).isEqualTo(2);
		// retry 전 시도(1번)의 늦은 실패는 이제 번호가 달라 무시된다.
		assertThat(step.fail(1, StepFailure.permanent("late"), T0, POLICY, NO_JITTER)).isEqualTo(FailureOutcome.IGNORED);
	}

	@Test
	void resume_ofNonDeadStep_isRejected() {
		IngestionStep step = dispatched();
		assertThatThrownBy(() -> step.resume(T0)).isInstanceOf(IllegalStateException.class);
	}

	private static IngestionStep dispatched() {
		IngestionStep step = IngestionStep.pending("A1", StepType.GENRE_CLASSIFICATION, T0);
		step.dispatch(T0, POLICY);
		return step;
	}
}
