package modi.backend.ingestion.domain.step;

/**
 * 워커가 보고하는 실패. 재시도할지는 오케스트레이터가 이 종류와 재시도 예산으로 정한다.
 * 무응답은 여기 없다. 무응답은 보고 자체가 없는 상태라 실패 값이 될 수 없다.
 */
public record StepFailure(Kind kind, String reason) {

	public enum Kind {
		/** 다시 하면 나을 수 있음(외부 API 일시 장애, 한도 초과). */
		RETRYABLE,
		/** 다시 해도 같음(잘못된 요청, 등록 조건 미충족, 스냅샷 결손). */
		PERMANENT,
		/** 보류: 회로가 열려 외부 API를 부르지 못함(대체할 API가 없는 호출). 시도 횟수를 쓰지 않고 열림 시간 뒤에 다시 지시한다. */
		HELD
	}

	public static StepFailure retryable(String reason) {
		return new StepFailure(Kind.RETRYABLE, reason);
	}

	public static StepFailure permanent(String reason) {
		return new StepFailure(Kind.PERMANENT, reason);
	}

	public static StepFailure held(String reason) {
		return new StepFailure(Kind.HELD, reason);
	}

	public boolean isHeld() {
		return kind == Kind.HELD;
	}

	public boolean isRetryable() {
		return kind == Kind.RETRYABLE;
	}
}
