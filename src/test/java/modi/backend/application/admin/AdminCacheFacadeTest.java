package modi.backend.application.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import modi.backend.application.exhibition.cache.ExhibitionCacheKey;
import modi.backend.application.exhibition.cache.ExhibitionCacheStore;

/**
 * - 관리자 캐시 현황이 저장소가 센 값을 어떻게 모으는지 고정
 *   - 키 7개를 빠짐없이, 화면 순서대로 보여 준다
 *   - 히트율은 히트 / (히트 + 미스)이고, 조회가 없으면 -1(0%와 구분)
 *   - 삭제 성공과 실패, 캐시 스위치 상태를 함께 보여 준다
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT) // 키 7개를 순회하므로, 지정하지 않은 키는 기본값 0으로 둔다
class AdminCacheFacadeTest {

	private static final String 최신순 = ExhibitionCacheKey.firstPage("latest");
	private static final String 건수 = ExhibitionCacheKey.COUNT;

	@Mock
	private ExhibitionCacheStore exhibitionCacheStore;

	@InjectMocks
	private AdminCacheFacade facade;

	@BeforeEach
	void 기본값() {
		lenient().when(exhibitionCacheStore.ttl()).thenReturn(Duration.ofMinutes(30));
		lenient().when(exhibitionCacheStore.isEnabled()).thenReturn(true);
	}

	@Test
	@DisplayName("캐시 키 7개를 빠짐없이 보여 준다 — 키가 늘면 용도 설명도 함께 더해야 한다")
	void 키_7개를_모두_보여준다() {
		AdminCacheResult.Overview overview = facade.overview();

		assertThat(overview.caches()).extracting(AdminCacheResult.CacheStat::key)
				.containsExactlyInAnyOrderElementsOf(ExhibitionCacheKey.all());
		assertThat(overview.caches()).hasSize(7);
		assertThat(overview.caches()).allSatisfy(stat -> {
			assertThat(stat.description()).isNotBlank();
			assertThat(stat.ttlSeconds()).isEqualTo(1800);
		});
	}

	@Test
	@DisplayName("히트율은 히트 / (히트 + 미스)이고, 조회가 없는 키는 -1이다")
	void 키별_히트율() {
		given(exhibitionCacheStore.counted(최신순, "hit")).willReturn(9L);
		given(exhibitionCacheStore.counted(최신순, "miss")).willReturn(1L);
		given(exhibitionCacheStore.counted(최신순, "load")).willReturn(1L);
		given(exhibitionCacheStore.exists(최신순)).willReturn(true);

		List<AdminCacheResult.CacheStat> caches = facade.overview().caches();

		AdminCacheResult.CacheStat latest = caches.stream().filter(c -> c.key().equals(최신순)).findFirst().orElseThrow();
		assertThat(latest.hits()).isEqualTo(9);
		assertThat(latest.misses()).isEqualTo(1);
		assertThat(latest.loads()).isEqualTo(1);
		assertThat(latest.hitRate()).isEqualTo(0.9);
		assertThat(latest.loaded()).isTrue();

		AdminCacheResult.CacheStat count = caches.stream().filter(c -> c.key().equals(건수)).findFirst().orElseThrow();
		assertThat(count.hitRate()).as("조회가 없으면 판단 불가").isEqualTo(-1);
		assertThat(count.loaded()).isFalse();
	}

	@Test
	@DisplayName("전체 히트율은 키들의 합으로 내고, 삭제 결과와 스위치 상태를 함께 보여 준다")
	void 전체_합계와_무효화_상태() {
		given(exhibitionCacheStore.counted(최신순, "hit")).willReturn(6L);
		given(exhibitionCacheStore.counted(최신순, "miss")).willReturn(1L);
		given(exhibitionCacheStore.counted(건수, "hit")).willReturn(2L);
		given(exhibitionCacheStore.counted(건수, "miss")).willReturn(1L);
		given(exhibitionCacheStore.evictCounted("success")).willReturn(4L);
		given(exhibitionCacheStore.evictCounted("failure")).willReturn(1L);
		given(exhibitionCacheStore.isEnabled()).willReturn(false);

		AdminCacheResult.Overview overview = facade.overview();

		assertThat(overview.totalHits()).isEqualTo(8);
		assertThat(overview.totalMisses()).isEqualTo(2);
		assertThat(overview.overallHitRate()).isEqualTo(0.8);
		assertThat(overview.invalidation().evictSuccess()).isEqualTo(4);
		assertThat(overview.invalidation().evictFailure()).isEqualTo(1);
		assertThat(overview.enabled()).isFalse();
	}

	@Test
	@DisplayName("아직 조회가 한 번도 없으면 전체 히트율도 -1이다")
	void 조회가_없으면_판단불가() {
		lenient().when(exhibitionCacheStore.counted(anyString(), anyString())).thenReturn(0L);

		assertThat(facade.overview().overallHitRate()).isEqualTo(-1);
	}
}
