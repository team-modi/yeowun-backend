package modi.backend.ingestion.notification.infra;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import lombok.extern.slf4j.Slf4j;

/**
 * 슬랙 알림 전용 실행기. 스레드 하나가 차례로 보내고, 종료할 때 진행 중인 알림이 끝나기를 기다린다.
 * 큐가 가득 차면 버리고 로그로 남긴다(글 Tier A: 유실되어도 상태 테이블에서 확인할 수 있다). 수집은 기다리거나 실패하지 않는다.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class SlackExecutorConfig {

	private static final int QUEUE_CAPACITY = 1000;
	private static final int AWAIT_TERMINATION_SECONDS = 20;

	/** 다른 비동기 작업이 이 실행기를 기본으로 쓰지 않게 이름으로만 쓴다. */
	@Bean(defaultCandidate = false)
	public ThreadPoolTaskExecutor slackExecutor() {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setThreadNamePrefix("slack-");
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setQueueCapacity(QUEUE_CAPACITY);
		executor.setRejectedExecutionHandler(
				(task, pool) -> log.error("알림 큐가 가득 차 알림을 버립니다. queue={}", pool.getQueue().size()));
		executor.setWaitForTasksToCompleteOnShutdown(true);
		executor.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
		return executor;
	}
}
