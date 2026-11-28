package modi.backend.ingestion.domain.collect;

/** 목록 수집 실행의 상태. 이름은 단계 상태와 같은 말을 쓴다. */
public enum CollectRunStatus {

	/** 아직 시작하지 않음. */
	PENDING,
	/** 한 서버가 맡아 실행 중. */
	RUNNING,
	/** 실패해 재시도 시각을 기다림. */
	RETRY_WAITING,
	/** 완료. */
	COMPLETED,
	/** 시도 상한을 넘겨 중단. 재처리로만 되살아난다. */
	HALTED
}
