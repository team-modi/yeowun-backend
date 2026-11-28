package modi.backend.application.exhibition.cache;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import lombok.RequiredArgsConstructor;

/**
 * - 전시가 바뀐 뒤의 캐시 삭제(Look Aside의 쓰기 쪽)
 *   - 관리자 수정, 수집 등록: Redis의 목록 캐시 키 7개
 *   - 캐시는 Redis 하나뿐이라 삭제 한 번으로 두 서버가 함께 새 값을 본다
 *
 * - 커밋 확정 뒤에만 지움(AFTER_COMMIT)
 *   - 커밋 전에 지우면, 커밋 전의 다른 조회가 옛 값을 다시 적재해 삭제가 헛일이 됨
 *   - 롤백된 경우엔 DB가 그대로인데 멀쩡한 캐시만 날아감
 *
 * - 새 값을 넣지 않고 지우기만 함
 *   - 다음 조회가 DB에서 읽어 적재함(조회 시 적재)
 *   - 삭제가 실패해도 예외는 나가지 않고, 그 키는 TTL(30분)로 만료됨
 *
 * - 캐시 스위치가 꺼져 있으면 Redis를 부르지 않음
 *   - Redis 장애로 스위치를 내린 동안 커밋마다 삭제를 시도하며 기다리지 않게 하려는 것
 */
@Component
@RequiredArgsConstructor
public class ExhibitionCacheEvictListener {

	private final ExhibitionCacheStore exhibitionCacheStore;

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void handle(ExhibitionAdminUpdatedEvent event) {
		evictLists();
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void handle(ExhibitionRegisteredEvent event) {
		evictLists();
	}

	private void evictLists() {
		if (exhibitionCacheStore.isEnabled()) {
			exhibitionCacheStore.evict(ExhibitionCacheKey.all()); // 키를 직접 지정해 한 번에 삭제
		}
	}
}
