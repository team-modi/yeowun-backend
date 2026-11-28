package modi.backend.ingestion.messaging;

/** 컨슈머 그룹 이름. 그룹은 읽는 쪽 모듈이 정한다. */
public record StreamGroup(String key) {

	public StreamGroup {
		if (key == null || key.isBlank()) {
			throw new IllegalArgumentException("group key is blank");
		}
	}
}
