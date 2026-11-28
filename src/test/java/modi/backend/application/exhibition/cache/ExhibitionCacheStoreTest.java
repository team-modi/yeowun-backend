package modi.backend.application.exhibition.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * - 전시 목록 Redis 캐시의 조회 흐름을 고정
 *   - 적중이면 원본을 읽지 않고, 미스면 원본을 읽어 TTL과 함께 저장한다
 *   - 같은 키의 동시 미스는 분산 락을 잡은 한 요청만 원본을 읽는다(캐시가 비는 순간 요청이 DB로 몰리지 않게)
 *   - Redis가 실패해도 요청은 원본에서 읽어 정상 응답한다
 *
 * - Redis는 메모리 맵으로 흉내 낸다(GET, SET, SET NX, 토큰 비교 후 삭제, DEL)
 */
class ExhibitionCacheStoreTest {

	private static final String KEY = ExhibitionCacheKey.COUNT;
	private static final String LOCK_KEY = KEY + ":lock";
	private static final Duration TTL = Duration.ofMinutes(30);

	private final Map<String, String> redis = new ConcurrentHashMap<>();
	private final AtomicBoolean redisDown = new AtomicBoolean();
	private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
	@SuppressWarnings("unchecked")
	private final ValueOperations<String, String> values = mock(ValueOperations.class);
	private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

	@BeforeEach
	@SuppressWarnings("unchecked")
	void fakeRedis() {
		lenient().when(redisTemplate.opsForValue()).thenReturn(values);
		lenient().when(values.get(anyString())).thenAnswer(inv -> {
			failIfDown();
			return redis.get(inv.<String>getArgument(0));
		});
		lenient().doAnswer(inv -> {
			failIfDown();
			redis.put(inv.getArgument(0), inv.getArgument(1));
			return null;
		}).when(values).set(anyString(), anyString(), any(Duration.class));
		lenient().when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv -> {
			failIfDown();
			return redis.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null;
		});
		lenient().when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenAnswer(inv -> {
			failIfDown();
			List<String> keys = inv.getArgument(1);
			return redis.remove(keys.get(0), inv.<String>getArgument(2)) ? 1L : 0L; // 자기 토큰일 때만 삭제
		});
		lenient().when(redisTemplate.hasKey(anyString())).thenAnswer(inv -> {
			failIfDown();
			return redis.containsKey(inv.<String>getArgument(0));
		});
		lenient().when(redisTemplate.delete(anyCollection())).thenAnswer(inv -> {
			failIfDown();
			Collection<String> keys = inv.getArgument(0);
			keys.forEach(redis::remove);
			return (long) keys.size();
		});
	}

	private void failIfDown() {
		if (redisDown.get()) {
			throw new RedisConnectionFailureException("down");
		}
	}

	/** 락 대기는 테스트가 빨리 끝나게 짧게 잡는다(확인 간격 10ms, 최대 대기 300ms). */
	private ExhibitionCacheStore store(boolean lock) {
		return new ExhibitionCacheStore(redisTemplate, JsonMapper.builder().build(), meterRegistry, true, false, lock,
				TTL, Duration.ofSeconds(3), Duration.ofMillis(10), Duration.ofMillis(300));
	}

	private double counted(String result) {
		return meterRegistry.counter("yeowun.exhibition.cache", "cache", "count:v1:all", "result", result).count();
	}

	@Test
	@DisplayName("적중: 캐시 값을 돌려주고 원본은 읽지 않는다")
	void 적중이면_원본을_읽지_않는다() {
		redis.put(KEY, "22776");
		AtomicInteger loads = new AtomicInteger();

		Long result = store(true).getOrLoad(KEY, Long.class, () -> (long) loads.incrementAndGet());

		assertThat(result).isEqualTo(22776L);
		assertThat(loads).hasValue(0);
		assertThat(redis).doesNotContainKey(LOCK_KEY);
	}

	@Test
	@DisplayName("미스: 락을 잡고 원본을 읽어 저장한 뒤 락을 푼다")
	void 미스면_락을_잡고_원본을_읽어_저장한다() {
		AtomicBoolean lockedWhileLoading = new AtomicBoolean();

		Long result = store(true).getOrLoad(KEY, Long.class, () -> {
			lockedWhileLoading.set(redis.containsKey(LOCK_KEY));
			return 22776L;
		});

		assertThat(result).isEqualTo(22776L);
		assertThat(lockedWhileLoading).isTrue();
		assertThat(redis).containsEntry(KEY, "22776").doesNotContainKey(LOCK_KEY);
		assertThat(counted("load")).isEqualTo(1.0);
	}

	@Test
	@DisplayName("동시 미스 50개: 락을 잡은 한 요청만 원본을 읽고 모두 같은 값을 받는다")
	void 동시_미스는_락을_잡은_한_요청만_원본을_읽는다() throws Exception {
		ExhibitionCacheStore store = store(true);
		int threads = 50;
		AtomicInteger loads = new AtomicInteger();
		CountDownLatch release = new CountDownLatch(1);
		Supplier<Long> slowLoader = () -> {
			loads.incrementAndGet();
			await(release);
			return 22776L;
		};

		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<Long>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> store.getOrLoad(KEY, Long.class, slowLoader)));
			}
			waitUntil(() -> counted("wait") == threads - 1); // 나머지 49개가 락을 못 잡고 기다리는 상태가 될 때까지
			release.countDown();

			for (Future<Long> result : results) {
				assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(22776L);
			}
		} finally {
			pool.shutdownNow();
		}
		assertThat(loads).hasValue(1);
		assertThat(redis).doesNotContainKey(LOCK_KEY);
	}

	@Test
	@DisplayName("락을 끄면 동시 미스 50개가 전부 원본을 읽는다(비교군)")
	void 락을_끄면_전부_원본을_읽는다() throws Exception {
		ExhibitionCacheStore store = store(false);
		int threads = 50;
		AtomicInteger loads = new AtomicInteger();
		CountDownLatch release = new CountDownLatch(1);
		Supplier<Long> slowLoader = () -> {
			loads.incrementAndGet();
			await(release);
			return 22776L;
		};

		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<Long>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> store.getOrLoad(KEY, Long.class, slowLoader)));
			}
			waitUntil(() -> loads.get() == threads);
			release.countDown();
			for (Future<Long> result : results) {
				assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(22776L);
			}
		} finally {
			pool.shutdownNow();
		}
		assertThat(loads).hasValue(threads);
	}

	@Test
	@DisplayName("다른 서버가 락을 잡고 있으면 원본을 읽지 않고, 캐시가 채워지면 그 값을 받는다")
	void 다른_서버가_조회_중이면_캐시가_채워지길_기다린다() throws Exception {
		redis.put(LOCK_KEY, "다른 서버의 토큰");
		AtomicInteger loads = new AtomicInteger();
		ExecutorService other = Executors.newSingleThreadExecutor();
		try {
			other.submit(() -> {
				Thread.sleep(60);
				redis.put(KEY, "22776"); // 다른 서버가 조회를 끝내고 캐시를 채움
				return null;
			});

			Long result = store(true).getOrLoad(KEY, Long.class, () -> (long) loads.incrementAndGet());

			assertThat(result).isEqualTo(22776L);
			assertThat(loads).hasValue(0);
			assertThat(redis).containsEntry(LOCK_KEY, "다른 서버의 토큰"); // 남의 락은 건드리지 않는다
		} finally {
			other.shutdownNow();
		}
	}

	@Test
	@DisplayName("락을 잡은 쪽이 끝나지 않으면 최대 대기 시간 뒤에 직접 원본을 읽는다")
	void 너무_오래_기다리면_직접_원본을_읽는다() {
		redis.put(LOCK_KEY, "돌아오지 않는 서버의 토큰");

		Long result = store(true).getOrLoad(KEY, Long.class, () -> 22776L);

		assertThat(result).isEqualTo(22776L);
		assertThat(counted("fallback")).isEqualTo(1.0);
		assertThat(redis).containsEntry(LOCK_KEY, "돌아오지 않는 서버의 토큰");
	}

	@Test
	@DisplayName("락이 만료돼 남이 다시 잡았으면 그 락은 지우지 않는다")
	void 해제는_자기가_잡은_락일_때만_한다() {
		Long result = store(true).getOrLoad(KEY, Long.class, () -> {
			redis.put(LOCK_KEY, "만료 뒤 다른 서버가 잡은 토큰");
			return 22776L;
		});

		assertThat(result).isEqualTo(22776L);
		assertThat(redis).containsEntry(LOCK_KEY, "만료 뒤 다른 서버가 잡은 토큰");
	}

	@Test
	@DisplayName("Redis 장애: 락 없이 원본에서 읽어 응답한다")
	void Redis가_죽어도_원본에서_읽어_응답한다() {
		redisDown.set(true);

		Long result = store(true).getOrLoad(KEY, Long.class, () -> 22776L);

		assertThat(result).isEqualTo(22776L);
	}

	@Test
	@DisplayName("역직렬화 실패: 미스로 취급해 원본에서 읽고 새 값으로 덮는다")
	void 역직렬화에_실패하면_원본에서_읽는다() {
		redis.put(KEY, "{깨진 값");

		Long result = store(true).getOrLoad(KEY, Long.class, () -> 22776L);

		assertThat(result).isEqualTo(22776L);
		assertThat(redis).containsEntry(KEY, "22776");
	}

	@Test
	@DisplayName("원본 조회 실패: 예외가 그대로 나가고 락은 풀려 다음 요청이 다시 읽는다")
	void 원본_조회가_실패하면_락을_풀고_다음_요청이_다시_읽는다() {
		ExhibitionCacheStore store = store(true);

		assertThatThrownBy(() -> store.getOrLoad(KEY, Long.class, () -> {
			throw new IllegalStateException("DB 실패");
		})).isInstanceOf(IllegalStateException.class).hasMessage("DB 실패");

		assertThat(redis).doesNotContainKey(LOCK_KEY);
		assertThat(store.getOrLoad(KEY, Long.class, () -> 22776L)).isEqualTo(22776L);
	}

	@Test
	@DisplayName("삭제: 키를 직접 지정해 지우고, 실패해도 예외가 나가지 않는다")
	void 삭제는_키를_직접_지정하고_실패를_삼킨다() {
		ExhibitionCacheStore store = store(true);
		ExhibitionCacheKey.all().forEach(k -> redis.put(k, "값"));

		store.evict(ExhibitionCacheKey.all());
		assertThat(redis).isEmpty();

		redisDown.set(true);
		store.evict(ExhibitionCacheKey.all());
	}

	@Test
	@DisplayName("계측: 조회 결과와 삭제 결과를 세어 관리자 화면이 읽게 한다")
	void 조회와_삭제_결과를_센다() {
		ExhibitionCacheStore store = store(true);

		store.getOrLoad(KEY, Long.class, () -> 22776L); // 미스 → DB 조회
		store.getOrLoad(KEY, Long.class, () -> 22776L); // 적중
		store.evict(List.of(KEY));
		redisDown.set(true);
		store.evict(List.of(KEY));

		assertThat(store.counted(KEY, "miss")).isEqualTo(1);
		assertThat(store.counted(KEY, "load")).isEqualTo(1);
		assertThat(store.counted(KEY, "hit")).isEqualTo(1);
		assertThat(store.counted(KEY, "fallback")).as("한 번도 없던 결과는 0").isZero();
		assertThat(store.evictCounted("success")).isEqualTo(1);
		assertThat(store.evictCounted("failure")).isEqualTo(1);
	}

	@Test
	@DisplayName("적재 확인: 키가 Redis에 있으면 참이고, Redis가 죽어 있으면 거짓이다")
	void 적재_여부를_알려준다() {
		ExhibitionCacheStore store = store(true);
		assertThat(store.exists(KEY)).isFalse();

		store.getOrLoad(KEY, Long.class, () -> 22776L);
		assertThat(store.exists(KEY)).isTrue();

		redisDown.set(true);
		assertThat(store.exists(KEY)).isFalse();
	}

	@Test
	@DisplayName("키: 요청 값을 그대로 쓰지 않고 정해진 코드로만 만든다")
	void 키는_정해진_코드로만_만든다() {
		assertThat(ExhibitionCacheKey.firstPage("LATEST")).isEqualTo("yeowun:exhibition:first-page:v1:latest");
		assertThat(ExhibitionCacheKey.firstPage(null)).isEqualTo("yeowun:exhibition:first-page:v1:latest");
		assertThat(ExhibitionCacheKey.firstPage("popular")).isEqualTo("yeowun:exhibition:first-page:v1:popular");
		assertThat(ExhibitionCacheKey.section("Ending-Soon")).isEqualTo("yeowun:exhibition:section:v1:ending-soon");
		assertThat(ExhibitionCacheKey.all()).hasSize(7).contains(ExhibitionCacheKey.COUNT);
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(5, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 5_000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > deadline) {
				throw new AssertionError("5초 안에 조건이 채워지지 않음");
			}
			Thread.sleep(5);
		}
	}
}
