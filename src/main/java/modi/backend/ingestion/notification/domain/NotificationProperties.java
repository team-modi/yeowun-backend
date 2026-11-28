package modi.backend.ingestion.notification.domain;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 알림 설정. 웹훅 URL이 비면 로그로만 남긴다. 일시적인 실패는 간격을 두고 제한된 횟수만 다시 보낸다. */
@ConfigurationProperties(prefix = "app.ingestion.notification")
public record NotificationProperties(String slackWebhookUrl, Retry retry) {

	public record Retry(int maxRetries, Duration delay, double multiplier) {
	}

	public NotificationProperties {
		if (retry == null) {
			retry = new Retry(3, Duration.ofSeconds(1), 2);
		}
	}
}
