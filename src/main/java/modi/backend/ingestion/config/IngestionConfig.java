package modi.backend.ingestion.config;

import java.util.List;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import modi.backend.ingestion.domain.collect.CollectPolicy;
import modi.backend.ingestion.domain.execution.StepWorkers;
import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.IngestionProperties;
import modi.backend.ingestion.domain.orchestration.RetryBackoff;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.messaging.MessagingProperties;

/**
 * 수집 조립. 순서, 정책(설정), 워커가 서로 맞는지 기동 때 확인한다.
 * 순서에 있는데 정책 설정이나 워커가 없으면 앱이 뜨지 않는다(운영 중에 커맨드가 아무도 읽지 않는 큐에 쌓이는 대신).
 */
@Configuration
@EnableConfigurationProperties(IngestionProperties.class)
public class IngestionConfig {

	@Bean
	public IngestionFlow ingestionFlow() {
		return IngestionFlow.STANDARD;
	}

	@Bean
	public IngestionPolicy ingestionPolicy(IngestionFlow flow, IngestionProperties properties,
			StepWorkers workers, MessagingProperties messaging) {
		List<StepType> missing = workers.missingFor(flow.stepTypes());
		if (!missing.isEmpty()) {
			throw new IllegalStateException("no worker for steps " + missing);
		}
		IngestionPolicy policy = IngestionPolicy.from(flow, properties);
		policy.requireLongerThanLongestCall(messaging.reclaimIdle());
		return policy;
	}

	@Bean
	public CollectPolicy collectPolicy(IngestionProperties properties) {
		IngestionProperties.Collect collect = properties.collect();
		IngestionProperties.Backoff backoff = collect.backoff();
		return new CollectPolicy(collect.startAt(), collect.lease(), collect.maxAttempts(),
				new RetryBackoff(backoff.base(), backoff.max(), backoff.jitterRatio()));
	}
}
