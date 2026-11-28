package modi.backend.ingestion.messaging;

/** PENDING은 아직 XADD 전, SENT는 XADD 후. */
public enum OutboxStatus {
	PENDING,
	SENT
}
