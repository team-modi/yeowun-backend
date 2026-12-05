package modi.backend.ingestion.infra.throttle;

import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.micrometer.core.instrument.MeterRegistry;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.GatePolicy;
import modi.backend.ingestion.domain.throttle.PermitGates;
import modi.backend.ingestion.domain.throttle.ThrottleProperties;
import modi.backend.ingestion.domain.throttle.ThrottleProperties.Mode;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * 허가 게이트 조립. mode가 NONE이면 게이트가 없다(게이트 전 동작). 잘못된 값은 기동 때 실패한다.
 *
 * <ul>
 *   <li>waitChunk는 Redis 명령 대기 한도보다 짧아야 한다(길면 BLOCK이 끝나기 전에 클라이언트가 시간 초과를 낸다)</li>
 *   <li>게이트가 걸린 단계는 허가를 기다리는 시간까지 더해도 응답 기한 안에 끝나야 한다({@link GatePolicy#worstWait})</li>
 * </ul>
 * 발급기({@link PermitIssuer})는 다른 배달 루프처럼 비상 정지 스위치 뒤의 컴포넌트다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ThrottleProperties.class)
public class ThrottleConfig {

	@Bean
	PermitGates permitGates(ThrottleProperties properties, IngestionPolicy ingestion, StringRedisTemplate redis,
			StreamReader reader, Clock clock, @Value("${spring.data.redis.timeout}") Duration redisTimeout,
			MeterRegistry meters) {
		if (properties.mode() == Mode.NONE) {
			return PermitGates.none();
		}
		PermitGates.Builder gates = PermitGates.builder();
		for (GatePolicy policy : properties.policies()) {
			validate(policy, ingestion, redisTimeout);
			gates.gate(policy.stream(), policy.group(),
					new MeteredPermitGate(new RedisStreamGate(policy, redis, reader, clock), policy, meters));
		}
		return gates.build();
	}

	static void validate(GatePolicy policy, IngestionPolicy ingestion, Duration redisTimeout) {
		if (policy.waitChunk().compareTo(redisTimeout) >= 0) {
			throw new IllegalStateException("app.ingestion.throttle wait-chunk %s must be shorter than spring.data.redis.timeout %s"
					.formatted(policy.waitChunk(), redisTimeout));
		}
		StepType step = ingestion.flow().stepTypes().stream()
				.filter(type -> IngestionQueues.commandOf(type).equals(policy.stream()))
				.findFirst()
				.orElseThrow(() -> new IllegalStateException("no step reads stream " + policy.stream().key()));
		StepPolicy stepPolicy = ingestion.policyOf(step);
		if (policy.worstWait(stepPolicy).compareTo(stepPolicy.timeout()) >= 0) {
			throw new IllegalStateException(("step %s can time out while waiting for permits: worst wait %s, timeout %s "
					+ "(lower max-in-flight or raise timeout)").formatted(step, policy.worstWait(stepPolicy), stepPolicy.timeout()));
		}
	}
}
