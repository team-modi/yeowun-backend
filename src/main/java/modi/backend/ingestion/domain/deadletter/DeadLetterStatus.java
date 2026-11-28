package modi.backend.ingestion.domain.deadletter;

/** OPEN은 원인 확인과 재처리를 기다리는 중, REPROCESSED는 재처리했거나 더 할 일이 없어 닫음. */
public enum DeadLetterStatus {
	OPEN,
	REPROCESSED
}
