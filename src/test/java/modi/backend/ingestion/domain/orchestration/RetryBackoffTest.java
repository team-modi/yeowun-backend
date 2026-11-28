package modi.backend.ingestion.domain.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class RetryBackoffTest {

	@Test
	void doublesFromBase_andStopsAtMax() {
		RetryBackoff backoff = new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(10), 0.0);
		assertThat(backoff.delay(1, 7L)).isEqualTo(Duration.ofSeconds(5));
		assertThat(backoff.delay(2, 7L)).isEqualTo(Duration.ofSeconds(10));
		assertThat(backoff.delay(3, 7L)).isEqualTo(Duration.ofSeconds(20));
		assertThat(backoff.delay(20, 7L)).isEqualTo(Duration.ofMinutes(10));
	}

	@Test
	void jitter_staysWithinRatio_andIsStableForSameSeed() {
		RetryBackoff backoff = new RetryBackoff(Duration.ofSeconds(10), Duration.ofMinutes(10), 0.2);
		Duration first = backoff.delay(1, 42L);
		assertThat(first).isBetween(Duration.ofSeconds(8), Duration.ofSeconds(12));
		assertThat(backoff.delay(1, 42L)).isEqualTo(first);
	}
}
