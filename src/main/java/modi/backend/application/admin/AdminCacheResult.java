package modi.backend.application.admin;

import java.util.List;

/**
 * 관리자 콘솔의 캐시 현황 결과. 내부 콘솔 전용이라 컨트롤러가 이 Result를 응답으로 직접 내보낸다.
 */
public final class AdminCacheResult {

	private AdminCacheResult() {
	}

	/**
	 * - 캐시 키 하나의 현황(이 서버가 센 누계)
	 *   - hits: 캐시에서 찾은 조회, misses: 캐시에 없던 조회, loads: DB에서 읽어 캐시를 채운 횟수
	 *   - waits: 락을 못 잡아 기다린 요청, fallbacks: 기다리다 직접 DB에서 읽은 요청
	 *   - hitRate가 -1이면 아직 조회가 없어 판단할 수 없다는 뜻(0%와 구분)
	 *   - loaded: 지금 Redis에 이 키가 올라가 있는가
	 */
	public record CacheStat(String key, String description, long ttlSeconds, long hits, long misses, long loads,
			long waits, long fallbacks, double hitRate, boolean loaded) {
	}

	/** 무효화(삭제) 경로의 건강 상태. 실패한 키는 TTL 동안 옛 값일 수 있다. */
	public record InvalidationHealth(long evictSuccess, long evictFailure) {
	}

	public record Overview(boolean enabled, List<CacheStat> caches, InvalidationHealth invalidation,
			long totalHits, long totalMisses, double overallHitRate) {
	}
}
