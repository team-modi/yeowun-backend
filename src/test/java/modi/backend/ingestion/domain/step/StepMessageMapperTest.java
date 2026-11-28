package modi.backend.ingestion.domain.step;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class StepMessageMapperTest {

	@Test
	void failureKind_survivesTheMessage() {
		for (StepFailure failure : new StepFailure[] {StepFailure.retryable("503"), StepFailure.permanent("404"),
				StepFailure.held("detail CIRCUIT_OPEN")}) {
			StepResult result = new StepResult("A1", StepType.DETAIL_COLLECTION, 2, failure);

			assertThat(StepMessageMapper.result(StepMessageMapper.resultFields(result))).isEqualTo(result);
		}
	}

	@Test
	void reportFromBeforeHeldExisted_isReadAsBefore() {
		// 순차 배포 중에는 held를 모르는 서버가 보낸 보고도 온다
		Map<String, String> fields = Map.of("externalId", "A1", "stepType", "DETAIL_COLLECTION", "attemptNo", "1",
				"success", "false", "retryable", "true", "error", "503");

		assertThat(StepMessageMapper.result(fields).failure()).isEqualTo(StepFailure.retryable("503"));
	}
}
