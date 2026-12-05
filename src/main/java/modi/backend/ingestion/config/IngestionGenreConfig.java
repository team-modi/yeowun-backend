package modi.backend.ingestion.config;

import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.observation.ObservationRegistry;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.ingestion.domain.external.IngestionGenreClassifier;
import modi.backend.ingestion.infra.ai.GeminiClient;
import modi.backend.ingestion.infra.ai.OpenAiClient;
import modi.backend.ingestion.infra.external.GuardedGenreClassifier;
import modi.backend.ingestion.infra.mock.MockGenreClassifier;
import modi.backend.ingestion.properties.GeminiProperties;
import modi.backend.ingestion.properties.GenreOpenAiProperties;

/**
 * 새 수집 경로의 장르 분류기 하나({@code ingestionGenreClassifier}). 분류기 선택은 기존 키({@code app.exhibition.genre.classifier})를
 * 그대로 따른다: gemini면 Gemini와 OpenAI를 묶은 {@link GuardedGenreClassifier}, 그 밖은 mock(제목 해시, 호출 0).
 * 타입은 허가 게이트의 차선을 받는 수집 포트({@link IngestionGenreClassifier})다.
 *
 * <ul>
 *   <li>Gemini, OpenAI 클라이언트는 이 경로 전용 연결로 만든다. 응답 시간 초과가 {@code app.ingestion.genre.timeout}(기본 10초)이고,
 *       사용자 전시의 동기 분류가 쓰는 공유 연결(60초)은 그대로 둔다</li>
 *   <li>빈으로 노출하지 않는다. 같은 타입 빈이 둘이 되면 기존 {@code GeminiClient}, {@code OpenAiClient} 생성자 주입이 흔들린다</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(IngestionGenreConfig.IngestionGenreProperties.class)
public class IngestionGenreConfig {

	@ConfigurationProperties(prefix = "app.ingestion.genre")
	public record IngestionGenreProperties(Duration timeout) {

		public IngestionGenreProperties {
			if (timeout == null || timeout.isNegative() || timeout.isZero()) {
				timeout = Duration.ofSeconds(10);
			}
		}
	}

	@Bean
	public IngestionGenreClassifier ingestionGenreClassifier(@Value("${app.exhibition.genre.classifier:mock}") String classifier,
			IngestionGenreProperties properties, GeminiProperties gemini, GenreOpenAiProperties openAi,
			ObservationRegistry observationRegistry, ExternalApiCallLogRecorder callLogRecorder, Clock clock,
			RetryRegistry retries, CircuitBreakerRegistry breakers) {
		if (!"gemini".equalsIgnoreCase(classifier)) {
			// mock에는 대체 공급자가 없어 차선을 무시한다(기본 메서드).
			return new MockGenreClassifier()::classify;
		}
		long timeoutSeconds = Math.max(1, properties.timeout().toSeconds());
		GeminiProperties ingestionGemini = new GeminiProperties(gemini.baseUrl(), gemini.apiKey(), gemini.model(),
				timeoutSeconds);
		GenreOpenAiProperties ingestionOpenAi = new GenreOpenAiProperties(openAi.baseUrl(), openAi.apiKey(),
				openAi.model(), timeoutSeconds);
		// 연결 조립은 기존 AiModelConfig의 것을 그대로 쓴다(빈이 아니라 새 인스턴스라 공유 빈은 그대로다).
		AiModelConfig connections = new AiModelConfig();
		return new GuardedGenreClassifier(
				new GeminiClient(connections.genreGeminiChatModel(ingestionGemini, observationRegistry), ingestionGemini),
				ingestionGemini.model(),
				new OpenAiClient(connections.genreOpenAiChatModel(ingestionOpenAi, observationRegistry), ingestionOpenAi),
				ingestionOpenAi.model(), callLogRecorder, clock, retries, breakers);
	}
}
