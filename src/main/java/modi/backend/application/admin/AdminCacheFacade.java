package modi.backend.application.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import modi.backend.application.exhibition.cache.ExhibitionCacheKey;
import modi.backend.application.exhibition.cache.ExhibitionCacheStore;

/**
 * - 관리자 콘솔의 캐시 현황
 *   - 전시 목록 Redis 캐시의 키 7개를 순회해 키별 히트율과 적재 상태를 모은다
 *   - 무효화(삭제) 경로의 건강 상태(Redis 삭제 실패)도 같은 화면에서 본다
 *
 * - 히트율의 출처는 저장소가 센 값({@link ExhibitionCacheStore})
 *   - Redis의 {@code keyspace_hits}를 쓰지 않는 이유는 그 값이 인스턴스 전체 것이라
 *     랭킹 기록과 AI 임시저장, 수집 스트림까지 섞여 캐시 히트율이 아니게 되기 때문
 *   - 서버마다 따로 센 값이라, 이 화면은 요청을 받은 서버 한 대의 누계다
 */
@Service
@RequiredArgsConstructor
public class AdminCacheFacade {

	/** 화면에 보일 순서와 용도. 키가 늘면 여기에도 더해야 한다(테스트가 {@link ExhibitionCacheKey#all()}과 맞는지 본다). */
	static final Map<String, String> DESCRIPTIONS = descriptions();

	private final ExhibitionCacheStore exhibitionCacheStore;

	public AdminCacheResult.Overview overview() {
		List<AdminCacheResult.CacheStat> caches = DESCRIPTIONS.entrySet().stream()
				.map(e -> statOf(e.getKey(), e.getValue()))
				.toList();

		long hits = caches.stream().mapToLong(AdminCacheResult.CacheStat::hits).sum();
		long misses = caches.stream().mapToLong(AdminCacheResult.CacheStat::misses).sum();
		long total = hits + misses;

		return new AdminCacheResult.Overview(exhibitionCacheStore.isEnabled(), caches,
				new AdminCacheResult.InvalidationHealth(
						exhibitionCacheStore.evictCounted("success"), exhibitionCacheStore.evictCounted("failure")),
				hits, misses, total == 0 ? -1 : (double) hits / total);
	}

	private AdminCacheResult.CacheStat statOf(String key, String description) {
		long hits = exhibitionCacheStore.counted(key, "hit");
		long misses = exhibitionCacheStore.counted(key, "miss");
		long total = hits + misses;
		return new AdminCacheResult.CacheStat(key, description, exhibitionCacheStore.ttl().toSeconds(),
				hits, misses, exhibitionCacheStore.counted(key, "load"),
				exhibitionCacheStore.counted(key, "wait"), exhibitionCacheStore.counted(key, "fallback"),
				total == 0 ? -1 : (double) hits / total,
				exhibitionCacheStore.exists(key));
	}

	private static Map<String, String> descriptions() {
		Map<String, String> map = new LinkedHashMap<>();
		map.put(ExhibitionCacheKey.section("ending-soon"), "메인 화면: 곧 끝나는 전시");
		map.put(ExhibitionCacheKey.section("opening-this-month"), "메인 화면: 이번 달 신규 전시");
		map.put(ExhibitionCacheKey.section("free"), "메인 화면: 무료 전시");
		map.put(ExhibitionCacheKey.firstPage("latest"), "탐색 화면: 최신순 첫 페이지");
		map.put(ExhibitionCacheKey.firstPage("ending"), "탐색 화면: 종료 임박순 첫 페이지");
		map.put(ExhibitionCacheKey.firstPage("popular"), "탐색 화면: 인기순 첫 페이지");
		map.put(ExhibitionCacheKey.COUNT, "필터 없는 목록의 전체 건수");
		return java.util.Collections.unmodifiableMap(map);
	}
}
