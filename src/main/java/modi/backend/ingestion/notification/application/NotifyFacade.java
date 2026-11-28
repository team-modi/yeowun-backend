package modi.backend.ingestion.notification.application;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.event.DeadLetterOpened;
import modi.backend.ingestion.event.ExhibitionRegistered;
import modi.backend.ingestion.notification.domain.NotifyService;

/** 알림 흐름. 수집 모듈이 공개한 이벤트 하나를 알림 하나로 바꾼다. */
@Service
@RequiredArgsConstructor
public class NotifyFacade {

	private final NotifyService notifyService;

	public void notifyRegistered(ExhibitionRegistered event) {
		notifyService.notifyRegistered(event.externalId());
	}

	public void notifyDeadLetter(DeadLetterOpened event) {
		notifyService.notifyDeadLetter(event.sourceQueue(), event.externalId(), event.stepType(), event.reason());
	}
}
