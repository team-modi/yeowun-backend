package modi.backend.ingestion.messaging;

import java.time.LocalDateTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 나갈 메시지 한 건. 상태 변경과 같은 트랜잭션에 쓰여, 상태만 바뀌고 메시지는 안 나가는 일을 막는다. */
@Entity(name = "MessagingOutboxMessage")
@Table(name = "outbox")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboxMessage {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "event_id", nullable = false, length = 36, updatable = false)
	private String eventId;

	@Convert(converter = StreamNameConverter.class)
	@Column(name = "stream", nullable = false, length = 50, updatable = false)
	private StreamName stream;

	@Column(name = "aggregate_id", nullable = false, length = 100, updatable = false)
	private String aggregateId;

	@Column(name = "payload", nullable = false, columnDefinition = "text", updatable = false)
	private String payload;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 10)
	private OutboxStatus status;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	@Column(name = "sent_at")
	private LocalDateTime sentAt;

	public static OutboxMessage pending(StreamName stream, String aggregateId, String payload, LocalDateTime now) {
		OutboxMessage message = new OutboxMessage();
		message.eventId = UUID.randomUUID().toString();
		message.stream = stream;
		message.aggregateId = aggregateId;
		message.payload = payload;
		message.status = OutboxStatus.PENDING;
		message.createdAt = now;
		return message;
	}

	public void markSent(LocalDateTime now) {
		status = OutboxStatus.SENT;
		sentAt = now;
	}
}
