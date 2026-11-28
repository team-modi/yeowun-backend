package modi.backend.ingestion.domain.orchestration;

import java.util.List;

/** 단계 이력 저장소. 덧붙이기만 한다. */
public interface StepHistoryRepository {

	void saveAll(List<StepTransitioned> transitions);

	List<StepTransitioned> findByExternalId(String externalId);
}
