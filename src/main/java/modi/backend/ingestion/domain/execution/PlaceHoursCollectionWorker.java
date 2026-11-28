package modi.backend.ingestion.domain.execution;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.application.exhibition.contract.PlaceHoursGateway;
import modi.backend.domain.exhibition.hours.OpeningHoursFormatter;
import modi.backend.domain.exhibition.hours.PlaceHoursData;
import modi.backend.domain.exhibition.hours.PlaceHoursStatus;
import modi.backend.ingestion.domain.data.PlaceHoursResult;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.external.PlaceHoursClient;
import modi.backend.ingestion.domain.snapshot.CultureDetailSnapshot;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.domain.snapshot.PlaceHoursSnapshot;
import modi.backend.ingestion.domain.snapshot.PlaceHoursSnapshot.Outcome;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.infra.culture.CultureFieldCodec;

/**
 * 영업시간 수집(여운 전용 단계): 전시장 이름과 상세의 주소로 영업시간을 받아 영업시간 스냅샷(place_hours_snapshot)으로 저장한다.
 *
 * <ul>
 *   <li>그 전시장의 영업시간을 이미 조회했으면 부르지 않는다(EXISTING). 유료 호출은 장소당 한 번이고, 정규화는 기존 값을 덮지 않는다</li>
 *   <li>다시 해도 같은 실패(키 오류 같은 4xx)는 영업시간 없이 진행한다(UNAVAILABLE). 영업시간 하나로 전시 등록을 막지 않는다</li>
 *   <li>다시 하면 나을 수 있는 실패(5xx, 시간 초과, 429)는 보통대로 재시도하고, 다 쓰면 DLQ로 간다</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class PlaceHoursCollectionWorker implements StepWorker<PlaceHoursSnapshot> {

	private final PlaceHoursClient hoursClient;
	private final PlaceHoursGateway placeHoursGateway;
	private final OpeningHoursFormatter openingHoursFormatter;
	private final SnapshotRepository snapshots;
	private final Clock clock;

	@Override
	public StepType stepType() {
		return StepType.HOURS_COLLECTION;
	}

	@Override
	public PlaceHoursSnapshot perform(StepCommand command, ExternalApiCalls calls) {
		CultureListSnapshot list = snapshots.findList(command.externalId())
				.orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: list"));
		CultureDetailSnapshot detail = snapshots.findDetail(command.externalId())
				.orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: detail"));
		String placeName = list.getPlace();
		if (placeName == null || placeName.isBlank()) {
			// 장소 이름이 없으면 정규화가 등록하지 않는다(PLACE_BLANK). 유료 호출을 하지 않는다.
			return snapshot(command, Outcome.UNAVAILABLE, null, null, null);
		}
		if (placeHoursGateway.hasHours(placeName)) {
			return snapshot(command, Outcome.EXISTING, null, null, null);
		}
		// 구글 질의는 "이름 주소"라 주소가 비면 빈 문자열로 넘긴다("null"이 질의에 섞이지 않게).
		String decodedAddr = CultureFieldCodec.decode(CultureFieldCodec.blankToNull(detail.getPlaceAddr()));
		String placeAddr = decodedAddr == null ? "" : decodedAddr;
		Optional<PlaceHoursResult> fetched;
		try {
			fetched = calls.request("hours", () -> hoursClient.fetch(placeName, placeAddr));
		} catch (ExternalApiException failure) {
			if (failure.retryable()) {
				throw failure;
			}
			return snapshot(command, Outcome.UNAVAILABLE, null, null, null);
		}
		if (fetched.isEmpty()) {
			return snapshot(command, Outcome.NOT_FOUND, null, null, PlaceHoursStatus.of(null, null));
		}
		PlaceHoursResult result = fetched.get();
		PlaceHoursData data = result.data();
		String formatted = data == null ? null : openingHoursFormatter.format(data.weeklyHours());
		return snapshot(command, Outcome.FETCHED, result, formatted, PlaceHoursStatus.of(data, formatted));
	}

	@Override
	public void saveSnapshot(StepCommand command, PlaceHoursSnapshot performed) {
		snapshots.saveHours(performed);
	}

	private PlaceHoursSnapshot snapshot(StepCommand command, Outcome outcome, PlaceHoursResult result,
			String formatted, PlaceHoursStatus status) {
		return new PlaceHoursSnapshot(command.externalId(), command.attemptNo(), outcome,
				outcome == Outcome.EXISTING ? null : hoursClient.vendor(),
				result == null ? null : result.placeId(), result == null ? null : result.displayNameText(),
				result == null ? null : result.formattedAddress(),
				result == null ? null : result.regularOpeningHoursJson(), formatted, status, LocalDateTime.now(clock));
	}
}
