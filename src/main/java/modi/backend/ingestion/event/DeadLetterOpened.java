package modi.backend.ingestion.event;

/** 도메인 이벤트: 처리 불가 메시지를 새로 보관했다. 사람이 원인을 확인하고 재처리해야 한다. */
public record DeadLetterOpened(String sourceQueue, String externalId, String stepType, String reason) {
}
