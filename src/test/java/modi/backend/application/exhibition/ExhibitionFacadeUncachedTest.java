package modi.backend.application.exhibition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import modi.backend.application.exhibition.cache.ExhibitionCacheKey;
import modi.backend.application.exhibition.cache.ExhibitionCacheStore;
import modi.backend.application.exhibition.custom.ExhibitionCustomService;
import modi.backend.application.exhibition.detail.ExhibitionDetailService;
import modi.backend.application.exhibition.list.ExhibitionListService;
import modi.backend.application.exhibition.ranking.ExhibitionRankingService;
import modi.backend.support.error.CoreException;
import modi.backend.support.error.ErrorType;

/**
 * - 캐시하지 않는 경로와 수동 삭제를 고정
 *   - 상세: 요청마다 조립하고(권한 판정 포함), 조회수와 랭킹 기록이 조회마다 한 번씩 남는다
 *   - 배너: 요청마다 랭킹에서 읽는다
 *   - 랭킹 재계산: 캐시를 건드리지 않는다
 *   - 관리자 수동 비우기: 목록 캐시 키 7개를 지운다
 */
@ExtendWith(MockitoExtension.class)
class ExhibitionFacadeUncachedTest {

	@Mock
	private ExhibitionListService exhibitionListService;
	@Mock
	private ExhibitionRankingService exhibitionRankingService;
	@Mock
	private ExhibitionDetailService exhibitionDetailService;
	@Mock
	private ExhibitionCustomService exhibitionCustomService;
	@Mock
	private ExhibitionCacheStore exhibitionCacheStore;

	@InjectMocks
	private ExhibitionFacade facade;

	private static ExhibitionResult.Detail 상세(long id) {
		return new ExhibitionResult.Detail(id, "CATALOG", "전시", "poster", LocalDate.of(2026, 3, 1),
				LocalDate.of(2026, 4, 30), "전시장", "SEOUL", "ART", "전시", "설명", "10:00-18:00", "무료",
				List.of(), List.of(), "기관", "url", 127.0, 37.5, "주소", "img", "02-000-0000", 10L, "종로구",
				"placeUrl", null, true, false, false);
	}

	@Test
	@DisplayName("상세: 요청마다 조립하고 개인화한 뒤 조회를 랭킹에 기록한다(캐시를 보지 않는다)")
	void getDetail_요청마다_조립() {
		ExhibitionResult.Detail shared = 상세(1L);
		ExhibitionResult.Detail personalized = shared.withPersonalization(true, false).withViewCount(11L);
		given(exhibitionDetailService.assembleShared(1L, 7L)).willReturn(shared);
		given(exhibitionDetailService.personalize(shared, 7L)).willReturn(personalized);

		ExhibitionResult.Detail result = facade.getDetail(new ExhibitionCriteria.Detail(1L, 7L));

		assertThat(result).isEqualTo(personalized);
		InOrder order = inOrder(exhibitionDetailService, exhibitionRankingService);
		order.verify(exhibitionDetailService).assembleShared(1L, 7L);
		order.verify(exhibitionDetailService).personalize(shared, 7L);
		order.verify(exhibitionRankingService).recordView(personalized);
		verifyNoInteractions(exhibitionCacheStore);
	}

	@Test
	@DisplayName("상세: 권한 판정에서 막히면 조회수와 랭킹 기록이 남지 않는다")
	void getDetail_권한없음() {
		willThrow(new CoreException(ErrorType.FORBIDDEN, "타인의 개인 전시 접근: 3"))
				.given(exhibitionDetailService).assembleShared(3L, 20L);

		assertThatThrownBy(() -> facade.getDetail(new ExhibitionCriteria.Detail(3L, 20L)))
				.isInstanceOf(CoreException.class);

		verify(exhibitionDetailService, never()).personalize(any(), any());
		verify(exhibitionRankingService, never()).recordView(any());
	}

	@Test
	@DisplayName("배너: 요청마다 랭킹에서 읽는다(캐시를 보지 않는다)")
	void banners_요청마다_랭킹에서() {
		List<ExhibitionResult.Banner> banners = List.of(new ExhibitionResult.Banner(1L, "전시", "banner-url",
				LocalDate.of(2026, 3, 1), LocalDate.of(2026, 4, 30), "전시장"));
		given(exhibitionRankingService.banners()).willReturn(banners);

		assertThat(facade.banners()).isEqualTo(banners);
		assertThat(facade.banners()).isEqualTo(banners);

		verify(exhibitionRankingService, org.mockito.Mockito.times(2)).banners();
		verifyNoInteractions(exhibitionCacheStore);
	}

	@Test
	@DisplayName("랭킹 재계산은 순위판만 다시 만들고 캐시를 건드리지 않는다")
	void rebuildRankings_캐시없음() {
		ExhibitionResult.RankingRebuild rebuilt = new ExhibitionResult.RankingRebuild(3, Map.of());
		given(exhibitionRankingService.rebuildAll()).willReturn(rebuilt);

		assertThat(facade.rebuildRankings()).isEqualTo(rebuilt);

		verifyNoInteractions(exhibitionCacheStore);
	}

	@Test
	@DisplayName("수동 비우기는 목록 캐시 키 7개를 지운다")
	void evictListCaches_키7개() {
		facade.evictListCaches();

		verify(exhibitionCacheStore).evict(ExhibitionCacheKey.all());
		assertThat(ExhibitionCacheKey.all()).hasSize(7);
	}
}
