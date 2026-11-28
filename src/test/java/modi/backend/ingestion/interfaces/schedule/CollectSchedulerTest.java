package modi.backend.ingestion.interfaces.schedule;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import modi.backend.ingestion.application.CollectFacade;

/** 목록 수집 스케줄러: 로컬 시드 모드면 v1 정기 수집처럼 건너뛰고, 확인 중 오류는 다음 주기로 넘긴다. */
class CollectSchedulerTest {

	private final CollectFacade collectFacade = mock(CollectFacade.class);
	private final CollectScheduler scheduler = new CollectScheduler(collectFacade);

	@Test
	void localSeedMode_skipsCollection() {
		ReflectionTestUtils.setField(scheduler, "localSeedEnabled", true);

		scheduler.collectIfDue();

		verify(collectFacade, never()).collectIfDue();
	}

	@Test
	void otherwise_checksTodaysCollection_andSwallowsFailures() {
		when(collectFacade.collectIfDue()).thenThrow(new IllegalStateException("db down"));

		scheduler.collectIfDue();

		verify(collectFacade).collectIfDue();
	}
}
