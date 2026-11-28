package modi.backend.ingestion.domain.orchestration;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

import modi.backend.ingestion.domain.step.StepType;

/**
 * 오케스트레이터가 따르는 정책: 전체 순서, 단계별 정책(타임아웃, 시도 상한, 동시 지시 상한), 재시도 백오프.
 * 순서에 있는 단계마다 정책이 있어야 하고, 서버 한 대만 남아도 장애 없이 응답 기한을 넘기지 않는 값이어야 한다.
 * 어기면 만들 때(기동 때) 실패한다.
 */
public record IngestionPolicy(IngestionFlow flow, Map<StepType, StepPolicy> stepPolicies, RetryBackoff backoff) {

	public IngestionPolicy {
		for (StepType stepType : flow.stepTypes()) {
			if (!stepPolicies.containsKey(stepType)) {
				throw new IllegalStateException("no policy for step " + stepType + " (app.ingestion.steps)");
			}
			StepPolicy stepPolicy = stepPolicies.get(stepType);
			if (stepPolicy.canTimeOutWithoutFailure()) {
				throw new IllegalStateException("step %s can time out without any failure: worst wait %s, timeout %s"
						.formatted(stepType, stepPolicy.worstWait(), stepPolicy.timeout()));
			}
		}
		// 보류 대기가 0이면 회로가 열린 동안 보류한 단계를 재지시 주기(1초)마다 다시 지시한다.
		if (backoff.hold().isZero()) {
			throw new IllegalStateException("app.ingestion.backoff.hold must be positive (circuit open duration)");
		}
		stepPolicies = Map.copyOf(stepPolicies);
	}

	public static IngestionPolicy from(IngestionFlow flow, IngestionProperties properties) {
		Map<StepType, StepPolicy> stepPolicies = new EnumMap<>(StepType.class);
		properties.steps().forEach((stepType, config) -> stepPolicies.put(stepType,
				new StepPolicy(config.workers(), config.timeout(), config.callTimeout(), config.maxAttempts(),
						config.maxInFlight())));
		IngestionProperties.Backoff backoff = properties.backoff();
		return new IngestionPolicy(flow, stepPolicies,
				new RetryBackoff(backoff.base(), backoff.max(), backoff.jitterRatio(),
						backoff.hold() == null ? Duration.ZERO : backoff.hold()));
	}

	/**
	 * 미확인 메시지를 넘겨받기까지의 시간은 가장 긴 한 건보다 길어야 한다. 짧으면 처리 중인 커맨드를 다른 컨슈머가 또 처리한다.
	 */
	public void requireLongerThanLongestCall(Duration reclaimIdle) {
		for (StepType stepType : flow.stepTypes()) {
			Duration callTimeout = policyOf(stepType).callTimeout();
			if (reclaimIdle.compareTo(callTimeout) <= 0) {
				throw new IllegalStateException("app.ingestion.messaging.reclaim-idle %s must be longer than call-timeout %s of %s"
						.formatted(reclaimIdle, callTimeout, stepType));
			}
		}
	}

	public StepPolicy policyOf(StepType stepType) {
		StepPolicy policy = stepPolicies.get(stepType);
		if (policy == null) {
			throw new IllegalArgumentException("unknown step " + stepType);
		}
		return policy;
	}
}
