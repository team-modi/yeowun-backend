package modi.backend.ingestion.domain.orchestration;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.GENRE_CLASSIFICATION;
import static modi.backend.ingestion.domain.step.StepType.HOURS_COLLECTION;
import static modi.backend.ingestion.domain.step.StepType.NORMALIZATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import modi.backend.ingestion.domain.step.StepType;

/** 수집 순서: 상세 → (장르, 영업시간 동시) → 정규화 및 저장. */
class IngestionFlowTest {

	private final IngestionFlow flow = IngestionFlow.STANDARD;

	@Test
	void standard_isDetailThenGenreAndHoursThenNormalize() {
		assertThat(flow.stepTypes()).containsExactly(DETAIL_COLLECTION, GENRE_CLASSIFICATION, HOURS_COLLECTION,
				NORMALIZATION);
		assertThat(flow.firstSteps()).containsExactly(DETAIL_COLLECTION);
		assertThat(flow.dependenciesOf(GENRE_CLASSIFICATION)).containsExactly(DETAIL_COLLECTION);
		assertThat(flow.dependenciesOf(HOURS_COLLECTION)).containsExactly(DETAIL_COLLECTION);
		assertThat(flow.dependenciesOf(NORMALIZATION)).containsExactlyInAnyOrder(GENRE_CLASSIFICATION, HOURS_COLLECTION);
		assertThat(flow.lastStep()).isEqualTo(NORMALIZATION);
	}

	@Test
	void detailDone_opensGenreAndHoursTogether() {
		Map<StepType, StepStatus> statuses = statuses(StepStatus.COMPLETED, StepStatus.PENDING, StepStatus.PENDING,
				StepStatus.PENDING);

		assertThat(flow.dispatchableSteps(statuses)).containsExactly(GENRE_CLASSIFICATION, HOURS_COLLECTION);
	}

	@Test
	void normalization_waitsForBothGenreAndHours() {
		Map<StepType, StepStatus> statuses = statuses(StepStatus.COMPLETED, StepStatus.COMPLETED,
				StepStatus.DISPATCHED, StepStatus.PENDING);
		assertThat(flow.dispatchableSteps(statuses)).as("영업시간이 아직이면 정규화를 지시하지 않는다").isEmpty();

		statuses.put(HOURS_COLLECTION, StepStatus.COMPLETED);
		assertThat(flow.dispatchableSteps(statuses)).containsExactly(NORMALIZATION);
	}

	@Test
	void dependencyWithoutRow_countsAsSatisfied() {
		// 정의가 바뀌기 전에 만들어진 전시는 새 단계 행이 없다. 없는 의존을 기다리면 영원히 멈춘다.
		Map<StepType, StepStatus> statuses = new EnumMap<>(StepType.class);
		statuses.put(GENRE_CLASSIFICATION, StepStatus.COMPLETED);
		statuses.put(NORMALIZATION, StepStatus.PENDING);
		assertThat(flow.dispatchableSteps(statuses)).containsExactly(NORMALIZATION);
	}

	@Test
	void constructor_rejectsCycleAndUnknownDependency() {
		assertThatThrownBy(() -> new IngestionFlow(List.of(
				new IngestionFlow.Step(DETAIL_COLLECTION, Set.of(GENRE_CLASSIFICATION)),
				new IngestionFlow.Step(GENRE_CLASSIFICATION, Set.of(DETAIL_COLLECTION)))))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new IngestionFlow(List.of(
				new IngestionFlow.Step(GENRE_CLASSIFICATION, Set.of(DETAIL_COLLECTION)))))
				.isInstanceOf(IllegalArgumentException.class);
	}

	private static Map<StepType, StepStatus> statuses(StepStatus detail, StepStatus genre, StepStatus hours,
			StepStatus normalize) {
		Map<StepType, StepStatus> statuses = new EnumMap<>(StepType.class);
		statuses.put(DETAIL_COLLECTION, detail);
		statuses.put(GENRE_CLASSIFICATION, genre);
		statuses.put(HOURS_COLLECTION, hours);
		statuses.put(NORMALIZATION, normalize);
		return statuses;
	}
}
