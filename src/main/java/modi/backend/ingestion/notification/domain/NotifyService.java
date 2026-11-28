package modi.backend.ingestion.notification.domain;

import org.springframework.core.retry.RetryException;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;

/**
 * 슬랙 알림. 일시적인 실패는 간격을 두고 제한된 횟수만 다시 보내고, 그래도 안 되면 로그로 남긴다.
 * 알림 실패는 수집에 영향을 주지 않으므로 예외를 밖으로 던지지 않는다.
 */
@Slf4j
@Service
public class NotifyService {

	private final SnapshotRepository snapshots;
	private final SlackSender slackSender;
	private final RetryTemplate retry;

	public NotifyService(SnapshotRepository snapshots, SlackSender slackSender, NotificationProperties properties) {
		this.snapshots = snapshots;
		this.slackSender = slackSender;
		this.retry = new RetryTemplate(RetryPolicy.builder()
				.maxRetries(properties.retry().maxRetries())
				.delay(properties.retry().delay())
				.multiplier(properties.retry().multiplier())
				.build());
	}

	public void notifyRegistered(String externalId) {
		String title = snapshots.findList(externalId).map(CultureListSnapshot::getTitle).orElse(externalId);
		send("새 전시가 등록됐어요: " + title + " (" + externalId + ")");
	}

	public void notifyDeadLetter(String sourceQueue, String externalId, String stepType, String reason) {
		send("처리하지 못한 수집이 있어요: %s 전시 %s 단계 %s 사유 %s".formatted(sourceQueue, orDash(externalId),
				orDash(stepType), reason));
	}

	private void send(String text) {
		try {
			retry.execute(() -> {
				slackSender.send(text);
				return null;
			});
		} catch (RetryException exhausted) {
			log.error("슬랙 알림을 보내지 못했습니다. text={}", text, exhausted.getCause());
		}
	}

	private static String orDash(String value) {
		return value == null ? "-" : value;
	}
}
