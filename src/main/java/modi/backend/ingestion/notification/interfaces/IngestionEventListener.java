package modi.backend.ingestion.notification.interfaces;

import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.event.DeadLetterOpened;
import modi.backend.ingestion.event.ExhibitionRegistered;
import modi.backend.ingestion.notification.application.NotifyFacade;

/**
 * 수집 모듈의 이벤트를 커밋 이후에 다른 스레드에서 받아 알린다. 롤백되면 알리지 않고, 슬랙이 느리거나 실패해도 수집은
 * 영향을 받지 않는다. 커밋 직후 프로세스가 종료되면 알림은 유실된다(알림 한 건의 유실 비용보다 outbox 운영 비용이 크다).
 */
@Component
@RequiredArgsConstructor
public class IngestionEventListener {

	private final NotifyFacade notifyFacade;

	@Async("slackExecutor")
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onRegistered(ExhibitionRegistered event) {
		notifyFacade.notifyRegistered(event);
	}

	@Async("slackExecutor")
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onDeadLetterOpened(DeadLetterOpened event) {
		notifyFacade.notifyDeadLetter(event);
	}
}
