package modi.backend.ingestion.config;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import modi.backend.support.time.AppTime;

/**
 * 수집이 쓰는 시간의 출처(KST). 커맨드 만료, 백오프, 응답 기한 재지시, 목록 수집 시작 시각이 모두 이 시계를 따르고,
 * 테스트는 앞으로 돌릴 수 있는 시계로 바꿔 끼운다. 코어가 Clock 빈을 만들면 그쪽을 쓴다.
 */
@Configuration
public class IngestionClockConfig {

	@Bean
	@ConditionalOnMissingBean(Clock.class)
	public Clock clock() {
		return AppTime.clock();
	}
}
