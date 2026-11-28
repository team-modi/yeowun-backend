package modi.backend.ingestion.infra.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.port.PlaceHoursProvider;
import modi.backend.support.time.AppTime;

/** 영업시간 어댑터: 구글을 부를 때만 감사를 남기고(mock은 외부 호출이 아니다), 구글의 실패를 수집의 말로 바꾼다. */
class PlaceHoursAdapterTest {

	private final PlaceHoursProvider provider = mock(PlaceHoursProvider.class);
	private final ExternalApiCallLogRecorder recorder = mock(ExternalApiCallLogRecorder.class);
	private final PlaceHoursAdapter adapter = new PlaceHoursAdapter(provider, recorder, AppTime.clock());

	@Test
	void mockProvider_leavesNoAudit() {
		when(provider.vendor()).thenReturn(PlaceHoursVendor.MOCK);
		when(provider.fetch(any(), any())).thenReturn(Optional.empty());

		adapter.fetch("전시장", "서울");

		verify(recorder, never()).record(any());
	}

	@Test
	void googleProvider_auditsEveryCall_withTheOutcome() {
		when(provider.vendor()).thenReturn(PlaceHoursVendor.GOOGLE);
		when(provider.fetch(any(), any())).thenReturn(Optional.empty());

		assertThat(adapter.fetch(" 전시장  A ", "서울")).isEmpty();

		verify(recorder).record(argThat(log -> log.getApi() == ExternalApi.GOOGLE
				&& log.getOutcome() == ExternalApiOutcome.NO_DATA && "전시장 A".equals(log.getRequestKey())));
	}

	@Test
	void googleFailures_areTranslated() {
		when(provider.vendor()).thenReturn(PlaceHoursVendor.GOOGLE);
		when(provider.fetch(any(), any())).thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE))
				.thenThrow(HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "quota", null, null, null))
				.thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "bad key", null, null, null));

		assertThatThrownBy(() -> adapter.fetch("전시장", "서울")).isInstanceOfSatisfying(ExternalApiException.class,
				failure -> assertThat(failure.retryable()).isTrue());
		assertThatThrownBy(() -> adapter.fetch("전시장", "서울")).isInstanceOfSatisfying(ExternalApiException.class,
				failure -> assertThat(failure.retryable()).isTrue());
		assertThatThrownBy(() -> adapter.fetch("전시장", "서울")).isInstanceOfSatisfying(ExternalApiException.class,
				failure -> assertThat(failure.retryable()).isFalse());
		verify(recorder, org.mockito.Mockito.times(3)).record(argThat(log -> log.getOutcome() == ExternalApiOutcome.FAILED));
	}
}
