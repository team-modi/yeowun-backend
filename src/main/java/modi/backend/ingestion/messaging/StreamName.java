package modi.backend.ingestion.messaging;

/** Redis 스트림 이름. 어떤 스트림이 있는지는 그 스트림을 쓰는 모듈이 정한다. */
public record StreamName(String key) {

	public StreamName {
		if (key == null || key.isBlank()) {
			throw new IllegalArgumentException("stream key is blank");
		}
	}
}
