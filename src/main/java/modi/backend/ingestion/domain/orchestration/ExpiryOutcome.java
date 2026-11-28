package modi.backend.ingestion.domain.orchestration;

/** 응답 기한이 지난 단계의 판정. REDISPATCH면 호출자가 이어서 다시 지시한다. */
public enum ExpiryOutcome {
	REDISPATCH,
	HALTED
}
