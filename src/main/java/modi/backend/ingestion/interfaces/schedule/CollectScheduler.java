package modi.backend.ingestion.interfaces.schedule;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.application.CollectFacade;

/**
 * 1분마다 오늘의 목록 수집이 남았는지 확인한다. 정해진 시각에 한 번만 도는 cron은 그 순간 앱이 없으면(재배포) 다음 날까지
 * 기회가 없다. 두 서버가 함께 확인해도 실행 기록을 잠가 한 서버만 맡는다.
 * 로컬 시드 모드(app.local-seed.enabled)면 v1 정기 수집과 같이 건너뛴다(로컬에서 실제 문화정보원을 부르지 않는다).
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.ingestion.messaging", name = "auto-delivery", havingValue = "true")
@RequiredArgsConstructor
public class CollectScheduler {

	private final CollectFacade collectFacade;

	@Value("${app.local-seed.enabled:false}")
	private boolean localSeedEnabled;

	@Scheduled(cron = "0 * * * * *")
	public void collectIfDue() {
		if (localSeedEnabled) {
			return;
		}
		try {
			collectFacade.collectIfDue();
		} catch (RuntimeException failure) {
			log.warn("목록 수집 확인 중 오류. 다음 주기에 다시 확인합니다.", failure);
		}
	}
}
