package modi.backend.ingestion.notification.infra;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.notification.domain.NotificationProperties;
import modi.backend.ingestion.notification.domain.SlackSender;

/** 웹훅 URL이 있으면 웹훅으로, 없으면 로그로 보낸다. 슬랙이 멈춰도 알림 스레드가 계속 잡히지 않게 타임아웃을 둔다. */
@Slf4j
@Configuration
@EnableConfigurationProperties(NotificationProperties.class)
public class SlackSenders {

	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
	private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

	@Bean
	SlackSender slackSender(NotificationProperties properties) {
		String url = properties.slackWebhookUrl();
		if (url == null || url.isBlank()) {
			log.info("슬랙 웹훅이 없어 알림을 로그로만 남깁니다.");
			return text -> log.info("[slack] {}", text);
		}
		JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
		factory.setReadTimeout(READ_TIMEOUT);
		RestClient client = RestClient.builder().requestFactory(factory).build();
		return text -> client.post().uri(url).contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("text", text)).retrieve().toBodilessEntity();
	}
}
