package modi.backend.application.exhibition.cache;

import java.util.List;

import modi.backend.domain.exhibition.catalog.ExhibitionSection;
import modi.backend.domain.exhibition.catalog.ExhibitionSort;

/**
 * - 전시 목록 Redis 캐시의 키
 *   - 형식: {@code 서비스:도메인:캐시 이름:버전:조회 조건}
 *   - 캐시에 담는 데이터의 모양이나 의미가 바뀌면 그 캐시의 버전을 올린다(v1 → v2)
 *     - 롤링 배포 중에는 이전 서버와 새 서버가 같은 Redis를 보므로, 버전이 다르면 서로의 데이터를 읽지 않는다
 *     - 이전 버전의 키는 지우지 않아도 TTL로 만료된다
 *
 * - 키는 요청 값을 그대로 이어 붙이지 않고 enum을 거친 코드로만 만든다
 *   - 같은 조회가 대소문자나 생략 여부로 다른 키가 되지 않게 하려는 것
 *   - 무효화 대상이 고정된 목록이라 패턴 검색(KEYS, SCAN) 없이 키를 직접 지운다
 */
public final class ExhibitionCacheKey {

	private static final String FIRST_PAGE = "yeowun:exhibition:first-page:v1:";
	private static final String SECTION = "yeowun:exhibition:section:v1:";

	/** 필터 없는 목록의 전체 건수. 정렬, 커서와 무관해 키가 하나다. */
	public static final String COUNT = "yeowun:exhibition:count:v1:all";

	private ExhibitionCacheKey() {
	}

	/** 필터 없는 탐색 첫 페이지(정렬마다 하나). */
	public static String firstPage(String sort) {
		return FIRST_PAGE + ExhibitionSort.from(sort).code();
	}

	/** 홈 섹션 첫 페이지(섹션마다 하나). 섹션은 자기 조건의 건수를 가져 페이지와 건수를 한 키에 담는다. */
	public static String section(String section) {
		return SECTION + ExhibitionSection.from(section).name().toLowerCase().replace('_', '-');
	}

	/** 전시가 바뀌면 지울 키 전부. */
	public static List<String> all() {
		return List.of(firstPage("latest"), firstPage("ending"), firstPage("popular"), COUNT,
				section("ending-soon"), section("opening-this-month"), section("free"));
	}
}
