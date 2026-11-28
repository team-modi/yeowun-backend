package modi.backend.application.exhibition;

import java.util.List;
import lombok.RequiredArgsConstructor;
import modi.backend.application.exhibition.cache.ExhibitionCacheKey;
import modi.backend.application.exhibition.cache.ExhibitionCacheStore;
import modi.backend.application.exhibition.custom.ExhibitionCustomService;
import modi.backend.application.exhibition.detail.ExhibitionDetailService;
import modi.backend.application.exhibition.ranking.ExhibitionRankingService;
import modi.backend.application.exhibition.list.ExhibitionListService;
import modi.backend.domain.exhibition.catalog.ExhibitionSort;
import org.springframework.stereotype.Service;

/**
 * 전시 사용자 유스케이스의 <b>단일 진입점</b>(03_전시.md). interfaces는 이 파사드만 호출하고, 실제 조율은 책임별 서비스가 맡는다 —
 * 목록/탐색({@link ExhibitionListService}) · 랭킹·배너({@link ExhibitionRankingService}) · 상세({@link ExhibitionDetailService}) · 개인
 * 전시 등록·삭제({@link ExhibitionCustomService}).
 *
 * <p><b>왜 갈랐나</b>: 한 클래스가 리포지토리 8개를 들고 있었고, 그중 작가·전시관·장르 분류기(AI)는 <b>등록에서만</b>
 * 쓰였다. 목록을 그리는 경로가 Gemini 클라이언트를 함께 들고 다닐 이유가 없다. 협력자가 갈리는 선을 그대로 잘랐다.
 *
 * <p>수집과 보강 파이프라인은 ingestion 슬라이스가 따로 담당한다.
 * 장소는 N:1, 상세는 1:1, 작가는 N:M 조인이라 응답 조립 시 애그리거트 루트 포트에서 읽어 모은다(API 계약 불변).
 */
@Service
@RequiredArgsConstructor
public class ExhibitionFacade {

    private final ExhibitionListService exhibitionListService;
    private final ExhibitionRankingService exhibitionRankingService;
    private final ExhibitionDetailService exhibitionDetailService;
    private final ExhibitionCustomService exhibitionCustomService;
    private final ExhibitionCacheStore exhibitionCacheStore;

    /**
     * 지역 필터 그룹 목록(디자인 병합 칩).
     */
    public List<ExhibitionResult.RegionGroup> getRegionGroups() {
        return exhibitionListService.getRegionGroups();
    }

    /**
     * - 목록/탐색(5.2)
     *   - 필터 미지정 시 오늘 진행 중인 전시를 기본 노출
     *
     * - Redis 캐시(Look Aside)에서 읽는 것은 셋. 키는 모두 7개({@link ExhibitionCacheKey})
     *   - 메인 화면 섹션 첫 페이지: 섹션마다 키 하나. 섹션은 자기 조건의 건수를 가져 페이지와 건수를 한 키에 담는다
     *   - 필터 없는 탐색 첫 페이지: 정렬마다 키 하나(최신순, 종료 임박순, 인기순)
     *   - 필터 없는 목록의 전체 건수: 키 하나. 정렬, 커서와 무관해 2페이지 이후도 같은 키를 쓴다
     *
     * - 전체 건수를 목록과 따로 캐시하는 이유
     *   - 첫 페이지 응답에 넣어 함께 캐시하면 2페이지부터는 요청마다 COUNT 쿼리가 다시 돈다
     *
     * - 필터가 붙었거나 거리순이면 캐시를 타지 않고 한 트랜잭션에서 목록과 건수를 읽는다
     *
     * - 캐시에는 요청자를 지운 공용 결과만 담고, 북마크 여부는 꺼낸 뒤 덮어쓴다
     *   - 로더 입력에서 요청자를 지우는 것이 {@link #anonymous}, 꺼낸 뒤 덮어쓰는 것이 {@code personalize}
     *   - 캐시에 개인화가 섞이면 먼저 도착한 사용자의 북마크 상태가 전 사용자에게 나감
     *   - 캐시를 타지 않은 목록은 조립할 때 이미 요청자 기준이라 다시 덮어쓰지 않는다
     *
     * - 캐시 스위치가 꺼져 있으면 Redis를 보지 않고 요청마다 DB에서 읽는다(비상 정지)
     *
     * - 트랜잭션을 걸지 않음
     *   - 캐시를 파사드에 올린 이유가 적중한 요청이 트랜잭션 프록시를 지나지 않게 하는 것
     *   - 여기 걸면 그 이득이 통째로 사라짐
     */
    public ExhibitionResult.ListPage search(ExhibitionCriteria.Search criteria) {
        if (!exhibitionCacheStore.isEnabled()) {
            return exhibitionListService.search(criteria);
        }
        if (isCachedSectionFirstPage(criteria)) {
            ExhibitionResult.ListPage shared = exhibitionCacheStore.getOrLoad(
                    ExhibitionCacheKey.section(criteria.section()), ExhibitionResult.ListPage.class,
                    () -> exhibitionListService.search(anonymous(criteria)));
            return exhibitionListService.personalize(shared, criteria.requesterId());
        }
        if (!criteria.isUnfiltered() || !ExhibitionSort.from(criteria.sort()).sortedByDatabase()) {
            return exhibitionListService.search(criteria);
        }
        long totalCount = exhibitionCacheStore.getOrLoad(ExhibitionCacheKey.COUNT, Long.class,
                () -> exhibitionListService.count(anonymous(criteria)).count());
        if (!isCachedFirstPage(criteria)) {
            return exhibitionListService.findPage(criteria).withTotalCount(totalCount);
        }
        ExhibitionResult.ListPage shared = exhibitionCacheStore.getOrLoad(
                ExhibitionCacheKey.firstPage(criteria.sort()), ExhibitionResult.ListPage.class,
                () -> exhibitionListService.findPage(anonymous(criteria)));
        return exhibitionListService.personalize(shared.withTotalCount(totalCount), criteria.requesterId());
    }

    /**
     * - 이 조회를 캐시가 서빙하는가(캐시 스위치가 켜져 있고, 캐시 대상 모양인가)
     *   - 화면 쪽이 "작은 첫 페이지를 캐시된 기본 크기 페이지에서 잘라 줄지"를 정할 때 묻는다
     */
    public boolean servesFromCache(ExhibitionCriteria.Search criteria) {
        return exhibitionCacheStore.isEnabled()
                && (isCachedFirstPage(criteria) || isCachedSectionFirstPage(criteria));
    }

    /** 필터 없는 탐색 첫 페이지(기본 크기, 커서 없음, DB가 정렬하는 정렬)인가. */
    private static boolean isCachedFirstPage(ExhibitionCriteria.Search criteria) {
        return criteria.isUnfiltered() && criteria.isPlainFirstPage()
                && ExhibitionSort.from(criteria.sort()).sortedByDatabase();
    }

    /** 홈 섹션 첫 페이지(최신순 한 벌)이고 섹션 캐시가 켜져 있는가. */
    private boolean isCachedSectionFirstPage(ExhibitionCriteria.Search criteria) {
        return exhibitionCacheStore.cachesSections() && criteria.section() != null
                && criteria.isPlainFirstPage() && ExhibitionSort.from(criteria.sort()) == ExhibitionSort.LATEST;
    }

    /**
     * 같은 필터의 총 건수. 목록과 같은 입력·같은 조건 조립 경로를 공유한다(필터가 어긋날 여지를 없앤다).
     */
    public ExhibitionResult.Count count(ExhibitionCriteria.Search criteria) {
        return exhibitionListService.count(criteria);
    }

    /**
     * - 홈 배너(E-10). 오늘 진행 중인 전시 중 최근 3일 조회수 상위 최대 3개(동점은 개막일 최신순)
     *   - 캐시하지 않고 요청마다 랭킹 순위판(Redis)과 전시(DB, id 조회)를 읽는다
     *   - 5분마다 다시 만든 순위가 다음 조회부터 바로 보인다
     */
    public List<ExhibitionResult.Banner> banners() {
        return exhibitionRankingService.banners();
    }

    /**
     * - 상세(5.3). 없으면 404, 타인의 CUSTOM이면 403
     *
     * - 캐시하지 않고 요청마다 DB에서 조립한다
     *   - 영업시간, 가격처럼 DB와 어긋나면 안 되는 값이고, 조립 쿼리가 id 조회라 캐시로 얻는 이득이 작다
     *
     * - 조회수는 {@code personalize}가 조회마다 DB에서 +1 함(인기 점수의 한 축, V62)
     *
     * - 랭킹 기록은 Redis에만 감 (조회 1번 = 기록 1번)
     */
    public ExhibitionResult.Detail getDetail(ExhibitionCriteria.Detail criteria) {
        ExhibitionResult.Detail shared = exhibitionDetailService.assembleShared(
                criteria.exhibitionId(), criteria.requesterId());
        ExhibitionResult.Detail detail = exhibitionDetailService.personalize(shared, criteria.requesterId());
        exhibitionRankingService.recordView(detail);
        return detail;
    }

    /**
     * 스냅샷/조회용 — 조회수 증가·개인화 없이 DB에서만 읽어 반환한다(기록 생성 등 내부 사용).
     */
    public ExhibitionResult.Detail getForSnapshot(Long exhibitionId, Long requesterId) {
        return exhibitionDetailService.getForSnapshot(exhibitionId, requesterId);
    }

    /**
     * 개인 전시 등록(5.4).
     */
    public ExhibitionResult.Created registerCustom(ExhibitionCriteria.CustomCreate criteria) {
        return exhibitionCustomService.registerCustom(criteria);
    }

    /**
     * 개인 전시(CUSTOM) 동반 삭제 — 본인이 등록한 CUSTOM만 soft-delete. 멱등.
     */
    public void deleteCustomOwnedBy(Long exhibitionId, Long ownerId) {
        exhibitionCustomService.deleteCustomOwnedBy(exhibitionId, ownerId);
    }

    /**
     * - 랭킹 순위판을 원본에서 다시 만듦(5분 배치 진입점)
     *   - 두 앱이 각자 불러도 결과가 같아 락을 두지 않음
     *   - 홈 배너는 캐시하지 않아, 다음 조회가 새 순위를 바로 읽음
     */
    public ExhibitionResult.RankingRebuild rebuildRankings() {
        return exhibitionRankingService.rebuildAll();
    }

    /**
     * - 목록 캐시 키 7개를 지움(관리자 수동 진입점)
     *   - 캐시는 Redis 하나뿐이라 삭제 한 번으로 두 서버가 함께 새 값을 봄
     *   - DB를 직접 고친 뒤 목록을 바로 새로 보이게 할 때 씀
     *
     * - 사용자 요청이 아니지만 진입점은 파사드에 둠
     *   - interfaces가 application 내부 컴포넌트를 직접 부르지 않게 하기 위함
     */
    public void evictListCaches() {
        exhibitionCacheStore.evict(ExhibitionCacheKey.all());
    }

    /**
     * - 캐시에 담을 익명 조회 입력 — 요청자만 지움
     *   - 관심 여부가 캐시에 굳지 않게 하는 것이 목적
     *   - 나머지 필드는 조회 조건이라 그대로 넘겨야 함
     *
     * - 요청자 외의 필드를 흘리거나 뒤바꾸면 캐시 키와 내용이 어긋남
     *   - 예: {@code section}을 흘리면 "무료 전시" 키에 전체 목록이 담김
     *   - 전부 {@code String}이라 컴파일로는 안 잡힘 — {@code ExhibitionFacadeRedisCacheTest}가 record를 통째로 비교
     */
    private static ExhibitionCriteria.Search anonymous(ExhibitionCriteria.Search c) {
        return new ExhibitionCriteria.Search(c.keyword(), c.section(), c.period(), c.region(), c.category(),
                c.date(), c.sort(), c.lat(), c.lng(), c.cursor(), c.size(), null);
    }
}
