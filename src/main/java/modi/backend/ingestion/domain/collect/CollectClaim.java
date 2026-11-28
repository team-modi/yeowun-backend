package modi.backend.ingestion.domain.collect;

import java.time.LocalDate;

/** 오늘의 목록 수집을 맡으려 한 결과. 맡았으면 시도 번호를 들고 다니며, 결과는 그 번호로만 반영된다. */
public record CollectClaim(Outcome outcome, LocalDate runDate, int attemptNo) {

	public enum Outcome {
		/** 이 서버가 맡았다. */
		CLAIMED,
		/** 할 일이 없거나 다른 서버가 하는 중. */
		NOT_DUE,
		/** 맡은 서버들이 계속 끝내지 못해 이번에 중단됐다. */
		HALTED
	}

	public boolean isClaimed() {
		return outcome == Outcome.CLAIMED;
	}

	public boolean isHalted() {
		return outcome == Outcome.HALTED;
	}
}
