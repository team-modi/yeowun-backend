package modi.backend.ingestion.domain.external;

import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreClassifier;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.domain.throttle.Lane;

/**
 * 수집 경로의 장르 분류 포트({@code ingestionGenreClassifier}). 코어 포트에 허가 게이트의 차선을 더한다.
 * 코어는 수집 슬라이스를 참조할 수 없어 코어 포트를 넓히지 않고 여기서 넓힌다.
 */
public interface IngestionGenreClassifier extends GenreClassifier {

	/**
	 * 허가 게이트가 정한 차선으로 분류한다. OVERFLOW면 주 공급자를 건너뛰고 대체 공급자로 바로 분류한다.
	 * 대체 공급자가 없는 구현은 차선을 무시한다.
	 */
	default GenreResult classify(GenreClassificationRequest request, Lane lane) {
		return classify(request);
	}
}
