package modi.backend.ingestion.domain.normalization;

/** 등록 조건을 만족하지 않는 이유. 다시 시도해도 풀리지 않는다. */
public enum RejectionReason {
	TITLE_BLANK,
	/** 장소 이름이 없음. 코어는 전시장 없는 전시를 받지 않는다(v1 등록 조건과 같다). */
	PLACE_BLANK,
	/** 종료일이 시작일보다 앞섬. */
	PERIOD_REVERSED
}
