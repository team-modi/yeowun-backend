package modi.backend.ingestion.domain.snapshot;

import java.time.LocalDateTime;
import java.util.Optional;

import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.data.CultureDetailPayload;

/**
 * 새 수집 경로의 스냅샷 저장소. 전시마다 종류별로 한 건이다(목록, 상세, 장르는 v1과 같은 표를 쓴다).
 *
 * <ul>
 *   <li>상세, 장르, 영업시간은 저장된 시도 번호보다 큰 시도의 값만 반영한다(메시지 버저닝). 재지시 뒤 이전 시도의 결과가
 *       늦게 와도 최신 시도의 값이 남고, 정규화는 스냅샷만 읽으므로 코어와 어긋나지 않는다</li>
 *   <li>읽기는 늘 원본 DB에서 한다. 방금 다른 단계가 커밋한 값을 읽으므로 복제본으로 가면 아직 없는 값을 본다</li>
 * </ul>
 */
public interface SnapshotRepository {

	/** 목록 원본을 쓴다. 호출자의 트랜잭션에서, 같은 전시가 이미 있으면 UK가 막는다. */
	void saveList(CatalogExhibitionData listed, LocalDateTime now);

	/** 이미 있는 목록 원본의 변경을 저장한다(원천이 고친 값). */
	void updateList(CultureListSnapshot snapshot);

	boolean existsList(String externalId);

	Optional<CultureListSnapshot> findList(String externalId);

	void saveDetail(String externalId, int attemptNo, CultureDetailPayload detail);

	Optional<CultureDetailSnapshot> findDetail(String externalId);

	void saveGenre(String externalId, int attemptNo, GenreResult genre, LocalDateTime classifiedAt);

	Optional<GenreSnapshot> findGenre(String externalId);

	void saveHours(PlaceHoursSnapshot snapshot);

	Optional<PlaceHoursSnapshot> findHours(String externalId);
}
