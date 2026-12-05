package modi.backend.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.lang.annotation.Annotation;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.Lifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.ClassUtils;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PostConstruct;
import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.OrchestrationFacade;
import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.IngestionProperties;
import modi.backend.ingestion.domain.orchestration.RetryBackoff;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.PermitGates;
import modi.backend.ingestion.domain.throttle.ThrottleProperties;
import modi.backend.ingestion.infra.throttle.PermitIssuer;
import modi.backend.ingestion.interfaces.delivery.DeadLetterConsumer;
import modi.backend.ingestion.interfaces.delivery.IngestionConsumerLoops;
import modi.backend.ingestion.interfaces.delivery.StepCommandConsumer;
import modi.backend.ingestion.interfaces.delivery.StepResultConsumer;
import modi.backend.ingestion.interfaces.delivery.StreamGroupInitializer;
import modi.backend.ingestion.interfaces.schedule.CollectScheduler;
import modi.backend.ingestion.messaging.MessagingProperties;
import modi.backend.ingestion.messaging.OutboxRelay;
import modi.backend.ingestion.messaging.OutboxRelayLoop;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/**
 * 비상 정지(안전 규칙 4, 결정 D13): {@code app.ingestion.messaging.auto-delivery} 하나로 목록 수집 스케줄러, 릴레이, 컨슈머 루프,
 * 넘겨받기, 재지시 주기, 장르 허가 발급기가 모두 멈춘다. 넘겨받기와 재지시 주기는 컨슈머 루프({@link IngestionConsumerLoops}) 안에서 돈다.
 */
class AutoDeliverySwitchTest extends IngestionIntegrationTest {

	private static final List<Class<?>> DELIVERY = List.of(OutboxRelayLoop.class, IngestionConsumerLoops.class,
			CollectScheduler.class, PermitIssuer.class);
	private static final String KEY = "app.ingestion.messaging.auto-delivery";
	private static final List<Class<?>> STARTUP_HOOKS = List.of(Lifecycle.class, ApplicationRunner.class,
			CommandLineRunner.class, InitializingBean.class, SmartInitializingSingleton.class);

	@Autowired
	ApplicationContext context;

	@Test
	void off_registersNoDeliveryBeans() {
		for (Class<?> type : DELIVERY) {
			assertThat(context.getBeanNamesForType(type)).as(type.getSimpleName()).isEmpty();
		}
	}

	@Test
	void switchTurnsEveryDeliveryLoopOnAndOff() {
		ApplicationContextRunner runner = new ApplicationContextRunner()
				.withUserConfiguration(OutboxRelayLoop.class, IngestionConsumerLoops.class, CollectScheduler.class,
						PermitIssuer.class)
				.withBean(OutboxRelay.class, () -> mock(OutboxRelay.class))
				.withBean(MessagingProperties.class,
						() -> new MessagingProperties(true, "switch-test", null, null, null, 0, null, 0))
				.withBean(java.time.Clock.class, java.time.Clock::systemDefaultZone)
				.withBean(OrchestrationFacade.class, () -> mock(OrchestrationFacade.class))
				.withBean(StepCommandConsumer.class, () -> mock(StepCommandConsumer.class))
				.withBean(StepResultConsumer.class, () -> mock(StepResultConsumer.class))
				.withBean(DeadLetterConsumer.class, () -> mock(DeadLetterConsumer.class))
				.withBean(StreamGroupInitializer.class, () -> mock(StreamGroupInitializer.class))
				.withBean(IngestionPolicy.class, AutoDeliverySwitchTest::policy)
				.withBean(IngestionProperties.class, () -> new IngestionProperties(null, null, null, null, null))
				.withBean(CollectFacade.class, () -> mock(CollectFacade.class))
				.withBean(PermitGates.class, PermitGates::none)
				.withBean(ThrottleProperties.class, () -> new ThrottleProperties(null, null))
				.withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
				.withBean(MeterRegistry.class, SimpleMeterRegistry::new);

		runner.run(context -> DELIVERY.forEach(type -> assertThat(context).as("키 없음").doesNotHaveBean(type)));
		runner.withPropertyValues(KEY + "=false")
				.run(context -> DELIVERY.forEach(type -> assertThat(context).doesNotHaveBean(type)));
		runner.withPropertyValues(KEY + "=true")
				.run(context -> DELIVERY.forEach(type -> assertThat(context).hasSingleBean(type)));
	}

	@Test
	void everyLoopOfTheNewPath_isBehindTheSwitch() throws Exception {
		// 수집 슬라이스 안에서 스스로 도는 것(@Scheduled 메서드, Lifecycle 구현)과 기동 때 스스로 무언가 하는 것(Runner,
		// InitializingBean, @PostConstruct)은 모두 이 스위치 뒤에 있어야 한다. 스위치를 꺼도 기동 때 Redis를 부르면 Redis 장애에 웹까지 멈춘다.
		// 조건(@Conditional)을 따지지 않고 슬라이스의 모든 클래스를 읽는다. 컴포넌트 스캐너는 꺼진 조건의 클래스를 건너뛴다.
		Set<Class<?>> loops = new java.util.HashSet<>();
		org.springframework.core.io.support.PathMatchingResourcePatternResolver resolver =
				new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
		org.springframework.core.type.classreading.MetadataReaderFactory readers =
				new org.springframework.core.type.classreading.CachingMetadataReaderFactory(resolver);
		for (org.springframework.core.io.Resource resource : resolver.getResources(
				"classpath*:modi/backend/ingestion/**/*.class")) {
			String className = readers.getMetadataReader(resource).getClassMetadata().getClassName();
			if (className.contains("Test")) {
				continue;
			}
			Class<?> type = ClassUtils.resolveClassName(className, getClass().getClassLoader());
			if (!type.isInterface() && (STARTUP_HOOKS.stream().anyMatch(hook -> hook.isAssignableFrom(type))
					|| hasMethodAnnotated(type, Scheduled.class) || hasMethodAnnotated(type, PostConstruct.class))) {
				loops.add(type);
			}
		}

		assertThat(loops).containsExactlyInAnyOrderElementsOf(DELIVERY);
		for (Class<?> loop : loops) {
			ConditionalOnProperty condition = loop.getAnnotation(ConditionalOnProperty.class);
			assertThat(condition).as(loop.getSimpleName()).isNotNull();
			assertThat(condition.prefix() + "." + condition.name()[0]).isEqualTo(KEY);
			assertThat(condition.havingValue()).isEqualTo("true");
			assertThat(condition.matchIfMissing()).as("키가 없으면 끈다").isFalse();
		}
	}

	private static boolean hasMethodAnnotated(Class<?> type, Class<? extends Annotation> annotation) {
		return Arrays.stream(type.getDeclaredMethods()).anyMatch(method -> method.isAnnotationPresent(annotation));
	}

	private static IngestionPolicy policy() {
		java.util.Map<StepType, StepPolicy> policies = new java.util.EnumMap<>(StepType.class);
		for (StepType step : StepType.values()) {
			policies.put(step, new StepPolicy(1, java.time.Duration.ofSeconds(30), java.time.Duration.ofSeconds(1), 3,
					1));
		}
		return new IngestionPolicy(IngestionFlow.STANDARD, policies,
				new RetryBackoff(java.time.Duration.ofSeconds(5), java.time.Duration.ofMinutes(1), 0.0,
						java.time.Duration.ofSeconds(60)));
	}
}
