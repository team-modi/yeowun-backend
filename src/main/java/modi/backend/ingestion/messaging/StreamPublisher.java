package modi.backend.ingestion.messaging;

import java.util.Map;

/** 스트림에 레코드 하나를 더하는 포트. 구현은 Redis XADD. */
public interface StreamPublisher {

	void publish(StreamName stream, Map<String, String> fields);
}
