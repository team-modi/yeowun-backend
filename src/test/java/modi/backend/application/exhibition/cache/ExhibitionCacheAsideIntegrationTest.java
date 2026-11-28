package modi.backend.application.exhibition.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import modi.backend.TestcontainersConfiguration;
import modi.backend.application.admin.AdminExhibitionFacade;
import modi.backend.application.exhibition.ExhibitionCriteria;
import modi.backend.application.exhibition.ExhibitionFacade;
import modi.backend.application.exhibition.ExhibitionResult;
import modi.backend.application.exhibition.contract.ExhibitionRegistrar;
import modi.backend.application.exhibition.contract.ExhibitionRegistration;
import modi.backend.domain.exhibition.catalog.Exhibition;
import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionPlace;
import modi.backend.domain.exhibition.catalog.ExhibitionPlaceRepository;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.domain.exhibition.catalog.ExhibitionRepository;
import modi.backend.domain.exhibition.genre.GenreProvider;

/**
 * - 실제 Redis와 트랜잭션 위에서 Look Aside가 설계대로 도는지 고정
 *   - 첫 조회는 DB에서 읽어 Redis에 담고, 다음 조회는 Redis에서 읽는다
 *   - 관리자 수정 커밋 뒤 목록 캐시 키가 지워진다
 *   - 수집 등록 커밋 뒤 목록 캐시 키가 지워진다
 *   - 상세는 캐시하지 않아, 수정한 값이 다음 조회에 바로 보인다
 *
 * - 목 단위 테스트로는 AFTER_COMMIT 리스너가 실제로 붙는지까지는 못 봄 — 그래서 실물로 확인
 *
 * - 단언은 이 컨텍스트 안에서 관찰되는 것으로 한다
 *   - 스위트 전체가 Redis 컨테이너 하나를 나눠 쓰고, 캐시된 다른 컨텍스트의 잔여 작업(수집 소비자의 등록 → 목록 삭제 등)이
 *     같은 키를 지울 수 있다 — "키가 있다"를 단언하면 실행 순서에 따라 흔들린다
 *   - 그래서 이 컨텍스트의 저장소가 센 값(DB 조회, 적중, 삭제 성공)과 "삭제 직후 키가 없다"로 본다
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.exhibition.enrich.scheduling-enabled=false")
class ExhibitionCacheAsideIntegrationTest {

	private static final String 최신순 = ExhibitionCacheKey.firstPage("latest");

	@Autowired
	private ExhibitionFacade exhibitionFacade;
	@Autowired
	private AdminExhibitionFacade adminExhibitionFacade;
	@Autowired
	private ExhibitionRegistrar exhibitionRegistrar;
	@Autowired
	private ExhibitionRepository exhibitionRepository;
	@Autowired
	private ExhibitionPlaceRepository exhibitionPlaceRepository;
	@Autowired
	private ExhibitionCacheStore cacheStore;
	@Autowired
	private StringRedisTemplate redis;

	private static final ExhibitionCriteria.Search 탐색첫페이지 = new ExhibitionCriteria.Search(
			null, null, null, null, null, null, "latest", null, null, null, null, null);

	@BeforeEach
	void 캐시비우기() {
		redis.delete(ExhibitionCacheKey.all());
	}

	private Long 진행중전시() {
		LocalDate today = LocalDate.now();
		ExhibitionPlace place = exhibitionPlaceRepository.resolveOrCreate("캐시IT전시장-" + UUID.randomUUID(),
				ExhibitionRegion.SEOUL, "종로구", 127.0, 37.5);
		Exhibition saved = exhibitionRepository.save(Exhibition.createCatalog("CACHE-IT-" + UUID.randomUUID(),
				"캐시 통합 전시", place.getId(), ExhibitionRegion.SEOUL, today.minusDays(1), today.plusDays(30),
				ExhibitionCategory.PAINTING, "poster", "detail", "기관"));
		return saved.getId();
	}

	@Test
	@DisplayName("탐색 첫 페이지와 전체 건수는 처음에 DB에서 읽어 Redis에 담고, 다음 조회는 Redis에서 읽는다")
	void 조회시_적재하고_다음은_적중() {
		진행중전시();
		long pageLoads = cacheStore.counted(최신순, "load");
		long pageHits = cacheStore.counted(최신순, "hit");
		long countLoads = cacheStore.counted(ExhibitionCacheKey.COUNT, "load");
		long countHits = cacheStore.counted(ExhibitionCacheKey.COUNT, "hit");

		ExhibitionResult.ListPage first = exhibitionFacade.search(탐색첫페이지);
		ExhibitionResult.ListPage second = exhibitionFacade.search(탐색첫페이지);

		assertThat(cacheStore.counted(최신순, "load") - pageLoads).as("목록은 DB에서 한 번만").isEqualTo(1);
		assertThat(cacheStore.counted(최신순, "hit") - pageHits).isEqualTo(1);
		assertThat(cacheStore.counted(ExhibitionCacheKey.COUNT, "load") - countLoads).as("건수도 DB에서 한 번만").isEqualTo(1);
		assertThat(cacheStore.counted(ExhibitionCacheKey.COUNT, "hit") - countHits).isEqualTo(1);
		assertThat(second).as("Redis에서 복원한 값이 DB에서 읽은 값과 같다").isEqualTo(first);
		assertThat(first.totalCount()).isPositive();
	}

	@Test
	@DisplayName("관리자 수정 커밋 뒤 목록 캐시 키가 지워지고, 상세는 고친 값이 바로 보인다")
	void 관리자수정_커밋뒤_삭제() {
		Long id = 진행중전시();
		exhibitionFacade.search(탐색첫페이지);
		exhibitionFacade.getDetail(new ExhibitionCriteria.Detail(id, null));

		long before = cacheStore.evictCounted("success");
		adminExhibitionFacade.editExhibition(id, "고친 제목", null, null, null);

		assertThat(cacheStore.evictCounted("success") - before).as("커밋 뒤 리스너가 키 7개를 한 번에 지움")
				.isGreaterThanOrEqualTo(1);
		assertThat(redis.hasKey(최신순)).isFalse();
		assertThat(redis.hasKey(ExhibitionCacheKey.COUNT)).isFalse();
		assertThat(exhibitionFacade.getDetail(new ExhibitionCriteria.Detail(id, null)).title())
				.as("상세는 캐시하지 않아 옛 제목이 남지 않는다").isEqualTo("고친 제목");
	}

	@Test
	@DisplayName("수집 등록 커밋 뒤 목록 캐시 키가 지워진다")
	void 수집등록_커밋뒤_목록삭제() {
		exhibitionFacade.search(탐색첫페이지);

		long before = cacheStore.evictCounted("success");
		LocalDate today = LocalDate.now();
		String title = "새로 들어온 전시 " + UUID.randomUUID();
		exhibitionRegistrar.register(new ExhibitionRegistration("CACHE-IT-REG-" + UUID.randomUUID(), title,
				"캐시IT등록장소-" + UUID.randomUUID(), ExhibitionRegion.SEOUL, "종로구", 127.0, 37.5,
				today, today.plusDays(30), ExhibitionCategory.PAINTING, "poster", "detail", "기관",
				"무료", "설명", "img", null, null, null, "회화", GenreProvider.MOCK, "mock"),
				LocalDateTime.now());

		assertThat(cacheStore.evictCounted("success") - before).isGreaterThanOrEqualTo(1);
		assertThat(redis.hasKey(최신순)).isFalse();
		assertThat(redis.hasKey(ExhibitionCacheKey.COUNT)).isFalse();
	}
}
