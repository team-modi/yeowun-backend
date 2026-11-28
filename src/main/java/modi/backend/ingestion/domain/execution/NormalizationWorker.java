package modi.backend.ingestion.domain.execution;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.application.exhibition.contract.ExhibitionRegistrar;
import modi.backend.application.exhibition.contract.PlaceHoursGateway;
import modi.backend.application.exhibition.contract.PlaceRegistrar;
import modi.backend.ingestion.domain.normalization.NormalizedExhibition;
import modi.backend.ingestion.domain.normalization.RegistrationSpecification;
import modi.backend.ingestion.domain.normalization.RejectionReason;
import modi.backend.ingestion.domain.snapshot.PlaceHoursSnapshot;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;

/**
 * 정규화 및 저장: 스냅샷(목록, 상세, 장르, 영업시간)을 다듬어 등록 조건을 확인하고 코어 계약으로 등록한다. 외부 API를 부르지 않는다.
 *
 * <ul>
 *   <li>등록은 전시 id 기준으로 멱등이다. 이미 등록된 전시면 코어가 아무것도 바꾸지 않고 그 id를 돌려준다</li>
 *   <li>영업시간은 영업시간 단계가 새로 조회한 경우(FETCHED, NOT_FOUND)에만 전시장에 반영한다. 이미 조회한 전시장(EXISTING)이나
 *       조회하지 못한 경우(UNAVAILABLE)는 기존 값을 그대로 둔다</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class NormalizationWorker implements StepWorker<NormalizationWorker.Normalized> {

	private final SnapshotRepository snapshots;
	private final ExhibitionRegistrar registrar;
	private final PlaceRegistrar placeRegistrar;
	private final PlaceHoursGateway placeHoursGateway;
	private final Clock clock;

	/** 정규화한 전시와 반영할 영업시간(영업시간 단계 행이 없던 전시면 비어 있다). */
	public record Normalized(NormalizedExhibition exhibition, PlaceHoursSnapshot hours) {
	}

	@Override
	public StepType stepType() {
		return StepType.NORMALIZATION;
	}

	@Override
	public Normalized perform(StepCommand command, ExternalApiCalls calls) {
		String externalId = command.externalId();
		NormalizedExhibition normalized = NormalizedExhibition.from(
				snapshots.findList(externalId).orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: list")),
				snapshots.findDetail(externalId)
						.orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: detail")),
				snapshots.findGenre(externalId)
						.orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: genre")));
		Set<RejectionReason> reasons = RegistrationSpecification.unsatisfiedReasons(normalized);
		if (!reasons.isEmpty()) {
			throw new StepRejectedException("REJECTED: " + reasons);
		}
		return new Normalized(normalized, snapshots.findHours(externalId).orElse(null));
	}

	@Override
	public void saveSnapshot(StepCommand command, Normalized performed) {
		LocalDateTime now = LocalDateTime.now(clock);
		NormalizedExhibition exhibition = performed.exhibition();
		registrar.register(exhibition.toRegistration(), now);
		PlaceHoursSnapshot hours = performed.hours();
		if (hours != null && hours.isToApply()) {
			long placeId = placeRegistrar.resolveOrCreate(exhibition.placeName(), exhibition.region(),
					exhibition.sigungu(), exhibition.gpsX(), exhibition.gpsY()).exhibitionPlaceId();
			placeHoursGateway.applyHours(placeId, hours.openingHoursText(), hours.hoursStatus(), hours.vendor(), now);
		}
	}
}
