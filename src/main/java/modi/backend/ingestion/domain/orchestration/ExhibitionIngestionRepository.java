package modi.backend.ingestion.domain.orchestration;

import java.util.Optional;

import modi.backend.ingestion.domain.orchestration.entity.ExhibitionIngestion;

/**
 * 전시 수집 애그리거트 저장소.
 * 바꾸려고 애그리거트를 얻는 길은 {@link #findForUpdate} 하나다. 화면용 읽기는 {@link IngestionStepRepository}의 조회를 쓴다.
 */
public interface ExhibitionIngestionRepository {

	/** 새 애그리거트를 단계 행과 함께 저장한다. 이미 있던 애그리거트의 변경은 트랜잭션 커밋 때 반영된다. */
	ExhibitionIngestion save(ExhibitionIngestion ingestion);

	boolean existsById(String externalId);

	/**
	 * 전시 행을 잠근 뒤(기다림) 단계 행을 잠금 조회로 읽어 붙인 애그리거트. 트랜잭션의 첫 조회여야 한다.
	 * 잠금 전에 단계 행을 일반 조회로 읽으면 REPEATABLE READ 스냅샷이 남아 상대 커밋을 못 본다.
	 */
	Optional<ExhibitionIngestion> findForUpdate(String externalId);

	/** 전시 행을 잠근다(다른 쪽이 잡고 있으면 건너뜀). 잡았으면 true. 재지시가 서버 두 대에서 겹치지 않게 한다. */
	boolean tryLock(String externalId);
}
