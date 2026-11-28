package modi.backend.ingestion.domain.step;

/**
 * 수집 단계의 종류. 오케스트레이터와 워커가 함께 쓰는 수집 모듈의 언어다.
 * 순서와 의존은 IngestionFlow가 정하고, 종류마다 워커가 하나 있다.
 */
public enum StepType {

	/** 상세 수집. */
	DETAIL_COLLECTION("detail"),
	/** 장르 분류. */
	GENRE_CLASSIFICATION("genre"),
	/** 전시장 영업시간 수집(여운). 장르와 함께 상세 뒤에 돈다. */
	HOURS_COLLECTION("hours"),
	/** 정규화 및 저장. */
	NORMALIZATION("normalize");

	private final String queueSuffix;

	StepType(String queueSuffix) {
		this.queueSuffix = queueSuffix;
	}

	/** 커맨드 큐 이름의 끝부분(collect.cmd.&lt;끝부분&gt;). */
	public String queueSuffix() {
		return queueSuffix;
	}
}
