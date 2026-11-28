package modi.backend.ingestion.domain.execution;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.data.CultureDetailPayload;
import modi.backend.ingestion.domain.external.CultureDetailClient;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;

/** 상세 수집: 문화포털 상세를 받아 상세 스냅샷(culture_detail_snapshot)으로 저장한다. */
@Component
@RequiredArgsConstructor
public class DetailCollectionWorker implements StepWorker<CultureDetailPayload> {

	private final CultureDetailClient detailClient;
	private final SnapshotRepository snapshots;

	@Override
	public StepType stepType() {
		return StepType.DETAIL_COLLECTION;
	}

	@Override
	public CultureDetailPayload perform(StepCommand command, ExternalApiCalls calls) {
		return calls.request("detail", () -> detailClient.fetch(command.externalId()));
	}

	@Override
	public void saveSnapshot(StepCommand command, CultureDetailPayload performed) {
		snapshots.saveDetail(command.externalId(), command.attemptNo(), performed);
	}
}
