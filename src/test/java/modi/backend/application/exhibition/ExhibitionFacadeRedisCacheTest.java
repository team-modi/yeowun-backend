package modi.backend.application.exhibition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;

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
import modi.backend.application.exhibition.custom.ExhibitionCustomService;
import modi.backend.application.exhibition.detail.ExhibitionDetailService;
import modi.backend.application.exhibition.list.ExhibitionListService;
import modi.backend.application.exhibition.ranking.ExhibitionRankingService;
import modi.backend.support.cache.CacheManager;

/**
 * - Redis 캐시 경로가 무엇을 캐시에서 읽고 무엇을 DB에서 읽는지 고정
 *   - 필터 없는 첫 페이지: 목록과 전체 건수를 각각 캐시에서
 *   - 필터 없는 2페이지 이후: 목록은 DB(건수 쿼리 없이), 전체 건수는 캐시에서
 *   - 필터가 붙은 목록: 캐시를 타지 않고 예전처럼 한 번에
 *
 * - 캐시에 담기는 값은 요청자를 지운 공용 결과여야 함(먼저 온 사용자의 북마크가 굳지 않게)
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ExhibitionFacadeRedisCacheTest {

	@Mock
	private ExhibitionListService exhibitionListService;
	@Mock
	private ExhibitionRankingService exhibitionRankingService;
	@Mock
	private ExhibitionDetailService exhibitionDetailService;
	@Mock
	private ExhibitionCustomService exhibitionCustomService;
	@Mock
	private CacheManager cacheManager;
	@Mock
	private ExhibitionCacheStore exhibitionCacheStore;

	@InjectMocks
	private ExhibitionFacade facade;

	private static final Long 요청자 = 7L;

	private static final ExhibitionResult.ListPage 목록 = new ExhibitionResult.ListPage(
			List.of(new ExhibitionResult.ListItem(1L, "CATALOG", "전시", "poster", LocalDate.of(2026, 3, 1),
					LocalDate.of(2026, 4, 30), "전시장", "SEOUL", "ART", null, 12, true, false)),
			"다음커서", true, 0L);

	private static ExhibitionCriteria.Search 조회(String section, String region, String sort, String cursor) {
		return new ExhibitionCriteria.Search(null, section, null, region, null, null, sort, null, null, cursor, null,
				요청자);
	}

	private static ExhibitionCriteria.Search 익명(ExhibitionCriteria.Search c) {
		return new ExhibitionCriteria.Search(c.keyword(), c.section(), c.period(), c.region(), c.category(), c.date(),
				c.sort(), c.lat(), c.lng(), c.cursor(), c.size(), null);
	}

	@BeforeEach
	void 캐시는_항상_미스() {
		given(exhibitionCacheStore.isEnabled()).willReturn(true);
		given(exhibitionCacheStore.getOrLoad(anyString(), any(), any()))
				.willAnswer(inv -> ((Supplier<?>) inv.getArgument(2)).get());
		given(exhibitionListService.personalize(any(), any())).willAnswer(inv -> inv.getArgument(0));
		given(exhibitionListService.count(any())).willReturn(new ExhibitionResult.Count(22776L, true));
	}

	@Test
	@DisplayName("필터 없는 첫 페이지: 목록과 전체 건수를 각각 캐시에서 읽고, 캐시에는 요청자를 지운 결과를 담는다")
	void 첫페이지는_목록과_건수를_각각_캐시에서() {
		ExhibitionCriteria.Search 첫페이지 = 조회(null, null, "popular", null);
		given(exhibitionListService.findPage(익명(첫페이지))).willReturn(목록);

		ExhibitionResult.ListPage result = facade.search(첫페이지);

		verify(exhibitionCacheStore).getOrLoad(eq(ExhibitionCacheKey.firstPage("popular")),
				eq(ExhibitionResult.ListPage.class), any());
		verify(exhibitionCacheStore).getOrLoad(eq(ExhibitionCacheKey.COUNT), eq(Long.class), any());
		verify(exhibitionListService).findPage(익명(첫페이지));
		verify(exhibitionListService).count(익명(첫페이지));
		verify(exhibitionListService).personalize(any(), eq(요청자));
		verify(exhibitionListService, never()).search(any());
		assertThat(result.totalCount()).isEqualTo(22776L);
		assertThat(result.nextCursor()).isEqualTo("다음커서");
	}

	@Test
	@DisplayName("필터 없는 2페이지: 목록은 DB에서 건수 쿼리 없이 읽고, 전체 건수는 캐시에서 읽는다")
	void 다음페이지는_건수만_캐시에서() {
		ExhibitionCriteria.Search 다음페이지 = 조회(null, null, "latest", "커서");
		given(exhibitionListService.findPage(다음페이지)).willReturn(목록);

		ExhibitionResult.ListPage result = facade.search(다음페이지);

		verify(exhibitionCacheStore).getOrLoad(eq(ExhibitionCacheKey.COUNT), eq(Long.class), any());
		verify(exhibitionCacheStore, never()).getOrLoad(anyString(), eq(ExhibitionResult.ListPage.class), any());
		verify(exhibitionListService).findPage(다음페이지); // 요청자 유지: 조립할 때 북마크가 이미 반영된다
		verify(exhibitionListService, never()).personalize(any(), any());
		verify(exhibitionListService, never()).search(any());
		assertThat(result.totalCount()).isEqualTo(22776L);
	}

	@Test
	@DisplayName("지역 필터: 캐시를 타지 않고 한 번에 읽는다")
	void 필터가_붙으면_캐시를_타지_않는다() {
		ExhibitionCriteria.Search 필터 = 조회(null, "SEOUL", "latest", null);
		given(exhibitionListService.search(필터)).willReturn(목록);

		facade.search(필터);

		verify(exhibitionListService).search(필터);
		verify(exhibitionCacheStore, never()).getOrLoad(anyString(), any(), any());
	}

	@Test
	@DisplayName("홈 섹션: 섹션 캐시가 꺼져 있으면 DB, 켜져 있으면 페이지와 건수를 한 키에서 읽는다")
	void 섹션은_스위치에_따라() {
		ExhibitionCriteria.Search 섹션 = 조회("free", null, "latest", null);
		given(exhibitionListService.search(any())).willReturn(목록);

		facade.search(섹션);
		verify(exhibitionListService).search(섹션);
		verify(exhibitionCacheStore, never()).getOrLoad(anyString(), any(), any());
		assertThat(facade.servesFromCache(섹션)).isFalse();

		given(exhibitionCacheStore.cachesSections()).willReturn(true);
		facade.search(섹션);
		verify(exhibitionCacheStore).getOrLoad(eq(ExhibitionCacheKey.section("free")),
				eq(ExhibitionResult.ListPage.class), any());
		verify(exhibitionListService).search(익명(섹션));
		assertThat(facade.servesFromCache(섹션)).isTrue();
	}

	@Test
	@DisplayName("거리순: 필터가 없어도 캐시를 타지 않는다(사용자 위치마다 결과가 다르다)")
	void 거리순은_캐시를_타지_않는다() {
		ExhibitionCriteria.Search 거리순 = new ExhibitionCriteria.Search(null, null, null, null, null, null, "distance",
				37.5, 127.0, null, null, 요청자);
		given(exhibitionListService.search(거리순)).willReturn(목록);

		facade.search(거리순);

		verify(exhibitionListService).search(거리순);
		verify(exhibitionCacheStore, never()).getOrLoad(anyString(), any(), any());
		assertThat(facade.servesFromCache(거리순)).isFalse();
	}
}
