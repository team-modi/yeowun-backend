package modi.backend.ingestion.domain.collect;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 목록 수집 실행 저장소. 바꾸려고 얻는 길은 {@link #findForUpdate} 하나다. */
public interface CollectRunRepository {

	/** 그날의 실행이 없으면 대기 상태로 만든다(있으면 그대로). */
	void openIfAbsent(LocalDate runDate);

	/** 그날의 실행을 잠가 꺼낸다. */
	Optional<CollectRun> findForUpdate(LocalDate runDate);

	/** 최근 날짜부터. page는 0부터. 관리 화면이 읽는다(잠그지 않는다). */
	List<CollectRun> findRecent(int page, int size);
}
