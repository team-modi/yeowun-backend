package modi.backend.ingestion.domain.orchestration;

/** 실패 보고를 반영한 결과. IGNORED는 이전 시도의 실패이거나 이미 지시 중이 아닌 단계라 버린 것. */
public enum FailureOutcome {
	IGNORED,
	RETRY_SCHEDULED,
	HALTED
}
