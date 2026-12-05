package modi.backend.ingestion.messaging;

import java.net.InetAddress;
import java.time.Duration;
import java.util.UUID;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 수집 메시징 설정. autoDelivery는 수집의 비상 정지 스위치다: 끄면 릴레이, 소비 루프(넘겨받기, 재지시, DLQ 보관 포함),
 * 목록 수집 스케줄러가 뜨지 않는다(운영은 환경 변수 INGESTION_AUTO_DELIVERY, 테스트는 끄고 직접 민다).
 * reclaimIdle은 확인되지 않은 메시지를 다른 컨슈머가 넘겨받기까지의 시간, maxDeliveries는 한 메시지를 전달하는 횟수의 상한이다.
 * instanceId는 컨슈머 이름의 앞부분이라 인스턴스마다 달라야 미확인 목록이 갈린다.
 * streamMaxLength는 수집 스트림 하나가 붙잡아 두는 메시지 수의 상한이다. 발행할 때마다 앞쪽을 대략 잘라(MAXLEN ~) 지우지 못한
 * 메시지(확인 뒤 XDEL 전에 멈춤, 읽는 워커가 없음)가 끝없이 쌓이지 않게 한다. 살아 있는 커맨드는 단계마다 max-in-flight까지라
 * 이 상한보다 훨씬 적다.
 */
@ConfigurationProperties(prefix = "app.ingestion.messaging")
public record MessagingProperties(
		boolean autoDelivery,
		String instanceId,
		Relay relay,
		Consumer consumer,
		Duration reclaimIdle,
		int maxDeliveries,
		Duration outboxRetention,
		long streamMaxLength) {

	/** batchDeadline은 한 묶음이 커넥션을 쥐는 시간의 상한. 넘으면 남은 건은 다음 바퀴로 넘긴다. */
	public record Relay(Duration interval, int batchSize, Duration batchDeadline) {
	}

	/** commandReadCount는 오래 걸리는 일을 나눠 맡는 큐, resultReadCount는 금방 끝나는 처리를 하는 큐에서 한 번에 읽는 건수. */
	public record Consumer(int commandReadCount, int resultReadCount, Duration block) {
	}

	public MessagingProperties {
		if (instanceId == null || instanceId.isBlank()) {
			instanceId = defaultInstanceId();
		}
		if (relay == null) {
			relay = new Relay(Duration.ofMillis(200), 50, Duration.ofSeconds(3));
		}
		if (consumer == null) {
			consumer = new Consumer(1, 10, Duration.ofSeconds(1));
		}
		if (reclaimIdle == null) {
			reclaimIdle = Duration.ofSeconds(30);
		}
		if (maxDeliveries < 1) {
			maxDeliveries = 3;
		}
		if (outboxRetention == null) {
			outboxRetention = Duration.ofDays(1);
		}
		if (streamMaxLength < 1) {
			streamMaxLength = 10_000;
		}
	}

	private static String defaultInstanceId() {
		try {
			return InetAddress.getLocalHost().getHostName() + "-" + UUID.randomUUID().toString().substring(0, 8);
		} catch (Exception unknownHost) {
			return "app-" + UUID.randomUUID().toString().substring(0, 8);
		}
	}
}
