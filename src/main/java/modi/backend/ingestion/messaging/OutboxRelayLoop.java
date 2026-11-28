package modi.backend.ingestion.messaging;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 릴레이 루프. 보낼 것이 없으면 interval만큼 쉬되, outbox 커밋 직후 깨우기 신호가 오면 바로 돈다.
 * 보낸 행은 보존 기간이 지나면 지운다. auto-delivery가 켜졌을 때만 뜬다.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.ingestion.messaging", name = "auto-delivery", havingValue = "true")
@RequiredArgsConstructor
public class OutboxRelayLoop implements SmartLifecycle {

	private static final long PURGE_EVERY_MILLIS = 10_000;

	private final OutboxRelay relay;
	private final MessagingProperties properties;
	private final Clock clock;

	private final Semaphore wake = new Semaphore(0);
	private volatile boolean running;
	private Thread thread;

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onOutboxAppended(OutboxAppender.OutboxAppended event) {
		wake.release();
	}

	@Override
	public void start() {
		running = true;
		thread = Thread.ofPlatform().name("messaging-relay").daemon(true).start(this::loop);
	}

	@Override
	public void stop() {
		running = false;
		wake.release();
		if (thread != null) {
			thread.interrupt();
			try {
				thread.join(5000);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	private void loop() {
		long lastPurge = 0;
		while (running) {
			try {
				int sent = relay.relay(properties.relay().batchSize());
				if (System.currentTimeMillis() - lastPurge > PURGE_EVERY_MILLIS) {
					relay.purgeSent(LocalDateTime.now(clock).minus(properties.outboxRetention()), 1000);
					lastPurge = System.currentTimeMillis();
				}
				if (sent == 0) {
					wake.tryAcquire(properties.relay().interval().toMillis(), TimeUnit.MILLISECONDS);
					wake.drainPermits();
				}
			} catch (InterruptedException interrupted) {
				return;
			} catch (RuntimeException failure) {
				log.warn("릴레이 중 오류", failure);
				try {
					Thread.sleep(properties.relay().interval().toMillis());
				} catch (InterruptedException interrupted) {
					return;
				}
			}
		}
	}
}
