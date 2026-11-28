package modi.backend.application.exhibition.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import modi.backend.TestcontainersConfiguration;
import modi.backend.application.exhibition.ExhibitionResult;

/**
 * - Redis에 담기는 값이 왕복하는지 실제 저장소와 실제 Redis로 검증
 *   - 값은 운영 {@code ObjectMapper}로 만든 JSON 문자열
 *   - 왕복이 깨지면 저장소가 조회 실패를 삼키고 DB로 폴백함
 *   - 즉 캐시가 영영 안 먹는데도 겉으로는 멀쩡해 보임 — 테스트 없이는 드러나지 않는 종류
 *
 * - {@code LocalDate}, 중첩 record, null 필드가 관문
 *   - 목록 항목은 시작일, 종료일이 {@code LocalDate}
 *   - {@code ListPage}는 {@code List<ListItem>}과 항목별 커서를 품은 중첩 구조
 *
 * - 키는 테스트마다 새로 만든다 — 스위트가 Redis 하나를 나눠 써도 다른 테스트와 겹치지 않게
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.ingestion.messaging.auto-delivery=false")
class ExhibitionCacheSerializationTest {

	@Autowired
	private ExhibitionCacheStore cacheStore;
	@Autowired
	private StringRedisTemplate redis;

	/** 저장소로 한 번 채운 뒤 다시 읽는다. 두 번째는 원본을 읽지 않고 Redis의 JSON에서 복원한 값이어야 한다. */
	private <T> T 왕복(T value, Class<T> type) {
		String key = "yeowun:exhibition:test:" + UUID.randomUUID();
		AtomicInteger loads = new AtomicInteger();
		try {
			cacheStore.getOrLoad(key, type, () -> {
				loads.incrementAndGet();
				return value;
			});
			T restored = cacheStore.getOrLoad(key, type, () -> {
				loads.incrementAndGet();
				return value;
			});
			assertThat(loads).as("두 번째 조회는 Redis에서 읽어야 한다").hasValue(1);
			return restored;
		} finally {
			redis.delete(key);
		}
	}

	private static ExhibitionResult.ListItem 항목() {
		return new ExhibitionResult.ListItem(1L, "CATALOG", "전시", "poster",
				LocalDate.of(2026, 3, 1), LocalDate.of(2026, 4, 30), "전시장", "SEOUL", "ART",
				null, 12, true, false);
	}

	@Test
	@DisplayName("목록 페이지가 Redis를 왕복해도 그대로다")
	void listPage_왕복() {
		ExhibitionResult.ListPage page = new ExhibitionResult.ListPage(List.of(항목()), "cursor-abc", true, 126L);

		assertThat(왕복(page, ExhibitionResult.ListPage.class)).isEqualTo(page);
	}

	@Test
	@DisplayName("항목별 커서를 담은 목록 페이지도 왕복한다 — 작은 첫 페이지를 자를 때 쓰는 값")
	void listPage_항목커서_왕복() {
		ExhibitionResult.ListPage page = new ExhibitionResult.ListPage(List.of(항목()), "cursor-1", true, 126L,
				List.of("cursor-1"));

		ExhibitionResult.ListPage restored = 왕복(page, ExhibitionResult.ListPage.class);

		assertThat(restored).isEqualTo(page);
		assertThat(restored.cursorAfter(0)).contains("cursor-1");
	}

	@Test
	@DisplayName("빈 페이지와 커서 없음도 왕복한다 — 마지막 페이지의 모양")
	void listPage_빈페이지_왕복() {
		ExhibitionResult.ListPage page = new ExhibitionResult.ListPage(List.of(), null, false, 0L);

		assertThat(왕복(page, ExhibitionResult.ListPage.class)).isEqualTo(page);
	}

	@Test
	@DisplayName("전체 건수(숫자 하나)도 왕복한다")
	void count_왕복() {
		assertThat(왕복(22776L, Long.class)).isEqualTo(22776L);
	}

	@Test
	@DisplayName("날짜는 타임스탬프 숫자가 아니라 ISO 문자열로 실리고, 모든 키에 TTL이 걸린다")
	void 날짜_ISO문자열과_TTL() {
		String key = "yeowun:exhibition:test:" + UUID.randomUUID();
		ExhibitionResult.ListPage page = new ExhibitionResult.ListPage(List.of(항목()), null, false, 1L);
		try {
			cacheStore.getOrLoad(key, ExhibitionResult.ListPage.class, () -> page);

			assertThat(redis.opsForValue().get(key)).contains("2026-03-01");
			assertThat(redis.getExpire(key)).isBetween(1L, cacheStore.ttl().toSeconds());
			assertThat(redis.hasKey(key + ":lock")).as("조회가 끝나면 락은 풀려 있다").isFalse();
		} finally {
			redis.delete(key);
		}
	}
}
