package modi.backend.ingestion.domain.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;

class StepWorkersTest {

	@Test
	void twoWorkersForOneStep_failAtStartup() {
		assertThatThrownBy(() -> new StepWorkers(List.of(worker(StepType.DETAIL_COLLECTION), worker(StepType.DETAIL_COLLECTION))))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("DETAIL");
	}

	@Test
	void missingFor_listsStepsWithoutWorker() {
		StepWorkers registry = new StepWorkers(List.of(worker(StepType.DETAIL_COLLECTION), worker(StepType.GENRE_CLASSIFICATION)));

		assertThat(registry.missingFor(List.of(StepType.values()))).containsExactly(StepType.HOURS_COLLECTION, StepType.NORMALIZATION);
		assertThat(registry.workerOf(StepType.GENRE_CLASSIFICATION)).isPresent();
	}

	private static StepWorker<String> worker(StepType stepType) {
		return new StepWorker<>() {
			@Override
			public StepType stepType() {
				return stepType;
			}

			@Override
			public String perform(StepCommand command, ExternalApiCalls calls) {
				return "";
			}

			@Override
			public void saveSnapshot(StepCommand command, String performed) {
			}
		};
	}
}
