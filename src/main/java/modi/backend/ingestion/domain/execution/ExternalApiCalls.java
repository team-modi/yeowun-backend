package modi.backend.ingestion.domain.execution;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.function.Supplier;

import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.throttle.Lane;

/**
 * 커맨드 메시지 하나가 부르는 외부 API(글 10번). 워커는 외부 API 호출을 이것으로 감싼다.
 *
 * <ol>
 *   <li>요청 기록: 요청하기 전에 커밋한다. 결과를 보고하기 전에 워커가 죽어도 요청한 사실이 남는다</li>
 *   <li>요청</li>
 *   <li>결과 기록: 응답을 받으면 성공, 외부 API가 실패를 알려 오면 실패와 사유로 갱신한다</li>
 * </ol>
 * 무응답이나 예상 못 한 예외로 끝나면 결과를 받지 못한 것이라 기록을 그대로 둔다(결과를 알 수 없는 요청). 그 단계는 결과 보고가
 * 없으니 오케스트레이터가 응답 시간 초과로 다시 지시한다.
 */
public final class ExternalApiCalls {

	private final ExternalApiCallRepository repository;
	private final Clock clock;
	private final String messageId;
	private final StepCommand command;
	private final Lane lane;

	ExternalApiCalls(ExternalApiCallRepository repository, Clock clock, String messageId, StepCommand command,
			Lane lane) {
		this.repository = repository;
		this.clock = clock;
		this.messageId = messageId;
		this.command = command;
		this.lane = lane;
	}

	/** 이번 실행이 허가 게이트에서 받은 차선. 게이트가 없는 큐는 PRIMARY다. */
	public Lane lane() {
		return lane;
	}

	public <T> T request(String api, Supplier<T> call) {
		long callId = repository.recordRequest(messageId, api, command, LocalDateTime.now(clock));
		T response;
		try {
			response = call.get();
		} catch (ExternalApiException failure) {
			repository.recordFailure(callId, failure.getMessage(), LocalDateTime.now(clock));
			throw failure;
		}
		repository.recordSuccess(callId, LocalDateTime.now(clock));
		return response;
	}
}
