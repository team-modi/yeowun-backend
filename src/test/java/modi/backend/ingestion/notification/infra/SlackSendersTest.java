package modi.backend.ingestion.notification.infra;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import com.sun.net.httpserver.HttpServer;

import modi.backend.ingestion.notification.domain.NotificationProperties;
import modi.backend.ingestion.notification.domain.SlackSender;

class SlackSendersTest {

	@Test
	void hangingWebhook_timesOut() throws IOException {
		CountDownLatch release = new CountDownLatch(1);
		HttpServer hanging = HttpServer.create(new InetSocketAddress(0), 0);
		hanging.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		hanging.createContext("/", exchange -> {
			try {
				release.await();
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		});
		hanging.start();
		try {
			SlackSender sender = new SlackSenders().slackSender(
					new NotificationProperties("http://localhost:" + hanging.getAddress().getPort() + "/", null));

			assertTimeoutPreemptively(Duration.ofSeconds(8), () -> assertThatThrownBy(() -> sender.send("알림"))
					.isInstanceOf(ResourceAccessException.class));
		} finally {
			release.countDown();
			hanging.stop(0);
		}
	}
}
