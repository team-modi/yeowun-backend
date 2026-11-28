package modi.backend.ingestion.domain.deadletter;

/** 처리 불가가 된 대상. */
public enum DeadLetterKind {

	/** 시도 상한을 넘겼거나 다시 해도 같은 실패라 중단된 단계. */
	STEP,
	/** 여러 번 전달해도 처리하지 못한 메시지(해석 불가, 처리 중 반복 오류). */
	MESSAGE,
	/** 시도 상한을 넘겨 중단된 하루의 목록 수집. */
	COLLECT_RUN
}
