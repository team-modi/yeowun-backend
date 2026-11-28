package modi.backend.ingestion.domain.deadletter;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Optional;

import jakarta.persistence.Column;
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
import modi.backend.ingestion.domain.step.StepType;

/** 보관한 처리 불가 메시지. 닫는 일(REPROCESSED)은 동시에 두 번 하지 않게 저장소의 조건부 변경으로만 한다. */
@Entity
@Table(name = "dead_letter")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DeadLetter {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "event_id", nullable = false, length = 36, updatable = false)
	private String eventId;

	@Enumerated(EnumType.STRING)
	@Column(name = "kind", nullable = false, length = 20, updatable = false)
	private DeadLetterKind kind;

	@Column(name = "source_queue", nullable = false, length = 50, updatable = false)
	private String sourceQueue;

	@Column(name = "external_id", length = 100, updatable = false)
	private String externalId;

	@Column(name = "step_type", length = 30, updatable = false)
	private String stepType;

	@Column(name = "reason", nullable = false, length = 500, updatable = false)
	private String reason;

	@Column(name = "payload", columnDefinition = "text", updatable = false)
	private String payload;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private DeadLetterStatus status;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	@Column(name = "reprocessed_at")
	private LocalDateTime reprocessedAt;

	public static DeadLetter open(String eventId, DeadLetterMessage message, LocalDateTime now) {
		DeadLetter deadLetter = new DeadLetter();
		deadLetter.eventId = eventId;
		deadLetter.kind = message.kind();
		deadLetter.sourceQueue = message.sourceQueue();
		deadLetter.externalId = message.externalId();
		deadLetter.stepType = message.stepType();
		deadLetter.reason = message.reason();
		deadLetter.payload = message.payload();
		deadLetter.status = DeadLetterStatus.OPEN;
		deadLetter.createdAt = now;
		return deadLetter;
	}

	/** 이 서버가 아는 단계면 그 단계. 없어진 단계나 해석 못 한 메시지면 비어 있다. */
	public Optional<StepType> knownStepType() {
		return Arrays.stream(StepType.values()).filter(known -> known.name().equals(stepType)).findFirst();
	}
}
