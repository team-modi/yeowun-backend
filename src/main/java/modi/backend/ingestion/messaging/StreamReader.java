package modi.backend.ingestion.messaging;

import java.time.Duration;
import java.util.List;

/** 스트림 소비 포트(XREADGROUP, XACK, 미확인 회수). 구현은 Redis. */
public interface StreamReader {

	/** 그룹이 없으면 만든다(스트림도 함께). */
	void ensureGroup(StreamName stream, StreamGroup group);

	/** 새 레코드를 읽는다. block이 null이면 기다리지 않는다. */
	List<StreamMessage> read(StreamName stream, StreamGroup group, String consumer, int count, Duration block);

	/** 확인하고 스트림에서 지운다(큐마다 그룹이 하나라 더 읽을 곳이 없다). */
	void ack(StreamName stream, StreamGroup group, String recordId);

	/** minIdle보다 오래 확인되지 않은 레코드를 consumer 앞으로 가져온다. deliveryCount는 이번 전달까지 센 값이다. */
	List<StreamMessage> claimIdle(StreamName stream, StreamGroup group, String consumer, Duration minIdle, int count);

	long pendingCount(StreamName stream, StreamGroup group);
}
