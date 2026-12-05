package modi.backend.ingestion.domain.execution;

import java.time.Clock;
import java.time.LocalDateTime;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import modi.backend.domain.exhibition.genre.GenreClassification;
import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreInstruction;
import modi.backend.domain.exhibition.genre.GenreKeyword;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.external.IngestionGenreClassifier;
import modi.backend.ingestion.domain.snapshot.CultureDetailSnapshot;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.data.CultureFieldCodec;

/**
 * 장르 분류: 목록과 상세 스냅샷으로 AI 분류를 받아 장르 스냅샷(genre_snapshot)으로 저장한다. 상세 스냅샷이 있어야 한다.
 * 입력은 v1과 같다(제목, 분야, 상세 설명, 장소, 분야명). 분류기는 새 경로 전용({@code ingestionGenreClassifier})이다.
 * 허가 게이트가 정한 차선을 분류기에 넘긴다(OVERFLOW면 대체 공급자로 바로 분류).
 */
@Component
public class GenreClassificationWorker implements StepWorker<GenreResult> {

	private final IngestionGenreClassifier genreClassifier;
	private final SnapshotRepository snapshots;
	private final Clock clock;

	public GenreClassificationWorker(@Qualifier("ingestionGenreClassifier") IngestionGenreClassifier genreClassifier,
			SnapshotRepository snapshots, Clock clock) {
		this.genreClassifier = genreClassifier;
		this.snapshots = snapshots;
		this.clock = clock;
	}

	@Override
	public StepType stepType() {
		return StepType.GENRE_CLASSIFICATION;
	}

	@Override
	public GenreResult perform(StepCommand command, ExternalApiCalls calls) {
		CatalogExhibitionData list = snapshots.findList(command.externalId())
				.orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: list")).toCatalogData();
		CultureDetailSnapshot detail = snapshots.findDetail(command.externalId())
				.orElseThrow(() -> new StepRejectedException("SNAPSHOT_MISSING: detail"));
		GenreClassification subject = new GenreClassification(list.title(),
				list.category() == null ? null : list.category().name(),
				CultureFieldCodec.decodeDescription(CultureFieldCodec.blankToNull(detail.getContents())), list.place(),
				null, list.realmName());
		GenreClassificationRequest request = new GenreClassificationRequest(GenreInstruction.STANDARD,
				GenreKeyword.all(), subject.toPromptText());
		return calls.request("genre", () -> genreClassifier.classify(request, calls.lane()));
	}

	@Override
	public void saveSnapshot(StepCommand command, GenreResult performed) {
		snapshots.saveGenre(command.externalId(), command.attemptNo(), performed, LocalDateTime.now(clock));
	}
}
