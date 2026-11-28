package modi.backend.application.exhibition.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * - 전시 목록 Redis 캐시(Look Aside)
 *   - 조회: 캐시를 먼저 보고, 없으면 원본(DB)을 읽어 캐시에 저장한다
 *   - 쓰기: 원본에만 쓰고, 캐시는 커밋 뒤에 지우기만 한다({@link ExhibitionCacheEvictListener})
 *   - 값은 JSON 문자열(String)이고 모든 키에 TTL을 건다
 *
 * - 캐시가 비어 있을 때 DB 조회는 분산 락을 잡은 한 요청만 한다
 *   - 캐시가 비어 있는 순간(TTL 만료, 삭제 직후, 배포 직후)에 요청이 몰리면 전부 DB로 간다
 *   - 락은 {@code SET NX PX}로 잡는다. 서버가 몇 대든 키 하나당 DB 조회는 한 번이다
 *   - 락을 못 잡은 요청은 DB로 가지 않고 {@link #POLL}마다 캐시를 다시 확인한다
 *   - 락에는 만료 시간({@link #LEASE})을 둔다. 락을 잡은 서버가 죽어도 그 시간 뒤에는 다른 요청이 이어받는다
 *   - 해제는 자기가 잡은 락일 때만 한다(토큰 비교 후 삭제). 만료 뒤 남이 잡은 락을 지우지 않으려는 것
 *   - {@link #WAIT}을 기다려도 캐시가 채워지지 않으면 직접 DB에서 읽는다(요청을 실패시키지 않는다)
 *   - Redis가 죽어 락을 잡을 수 없으면 락 없이 DB에서 읽는다
 *
 * - Redis 장애가 요청 실패로 이어지지 않는다
 *   - 조회 실패와 역직렬화 실패는 미스로 취급해 DB에서 읽고, 저장과 삭제 실패는 로그만 남긴다
 *
 * - 기본은 꺼져 있다({@code app.exhibition-cache.enabled})
 */
@Slf4j
@Component
public class ExhibitionCacheStore {

	private static final String METRIC = "yeowun.exhibition.cache";
	private static final String KEY_PREFIX = "yeowun:exhibition:";

	/** 락 만료 시간. 평소 DB 조회(수십 ms)보다 충분히 길고, 락을 잡은 서버가 죽었을 때 기다릴 수 있는 시간이다. */
	static final Duration LEASE = Duration.ofSeconds(3);
	/** 락을 못 잡은 요청이 캐시를 다시 확인하는 간격. */
	static final Duration POLL = Duration.ofMillis(50);
	/** 락을 못 잡은 요청이 기다리는 최대 시간. 넘기면 직접 DB에서 읽는다. */
	static final Duration WAIT = Duration.ofSeconds(3);

	/** 자기가 잡은 락일 때만 지운다. */
	private static final RedisScript<Long> UNLOCK = new DefaultRedisScript<>(
			"if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
			Long.class);

	private final StringRedisTemplate redisTemplate;
	private final ObjectMapper objectMapper;
	private final MeterRegistry meterRegistry;
	private final boolean enabled;
	private final boolean sections;
	private final boolean lock;
	private final Duration ttl;
	private final Duration lease;
	private final Duration poll;
	private final Duration wait;

	@Autowired
	public ExhibitionCacheStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
			MeterRegistry meterRegistry,
			@Value("${app.exhibition-cache.enabled:false}") boolean enabled,
			@Value("${app.exhibition-cache.sections:false}") boolean sections,
			@Value("${app.exhibition-cache.lock:true}") boolean lock,
			@Value("${app.exhibition-cache.ttl:30m}") Duration ttl) {
		this(redisTemplate, objectMapper, meterRegistry, enabled, sections, lock, ttl, LEASE, POLL, WAIT);
	}

	/** 락의 시간 값을 바꿔 볼 수 있는 생성자(테스트용). */
	ExhibitionCacheStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper, MeterRegistry meterRegistry,
			boolean enabled, boolean sections, boolean lock, Duration ttl, Duration lease, Duration poll,
			Duration wait) {
		this.redisTemplate = redisTemplate;
		this.objectMapper = objectMapper;
		this.meterRegistry = meterRegistry;
		this.enabled = enabled;
		this.sections = sections;
		this.lock = lock;
		this.ttl = ttl;
		this.lease = lease;
		this.poll = poll;
		this.wait = wait;
	}

	public boolean isEnabled() {
		return enabled;
	}

	/** 홈 섹션 첫 페이지도 캐시하는가. */
	public boolean cachesSections() {
		return enabled && sections;
	}

	public <T> T getOrLoad(String key, Class<T> type, Supplier<T> loader) {
		T cached = get(key, type); // 1. 캐시 조회
		if (cached != null) {
			count(key, "hit");
			return cached;
		}
		count(key, "miss");
		if (!lock) {
			return load(key, loader);
		}

		String lockKey = key + ":lock";
		String token = UUID.randomUUID().toString();
		long deadline = System.nanoTime() + wait.toNanos();
		boolean waited = false;
		while (true) {
			Boolean locked = tryLock(lockKey, token); // 2. 락 시도
			if (locked == null) {
				return load(key, loader); // Redis 장애: 락 없이 DB에서 읽는다
			}
			if (locked) {
				try {
					T filled = get(key, type); // 락을 기다리는 사이 다른 요청이 채웠을 수 있다
					return filled != null ? filled : load(key, loader); // 3. 락을 잡은 요청만 DB 조회 4. 캐시 저장
				} finally {
					unlock(lockKey, token);
				}
			}
			if (!waited) {
				count(key, "wait");
				waited = true;
			}
			if (System.nanoTime() >= deadline) {
				count(key, "fallback");
				return load(key, loader); // 너무 오래 기다렸다: 직접 DB에서 읽는다
			}
			sleep(poll); // 5. 락을 못 잡으면 잠깐 기다렸다가 캐시를 다시 확인
			T filled = get(key, type);
			if (filled != null) {
				return filled;
			}
		}
	}

	public void evict(Collection<String> keys) {
		try {
			redisTemplate.delete(keys);
		} catch (RuntimeException e) {
			log.warn("전시 목록 캐시 삭제 실패, TTL({}) 안에 만료된다", ttl, e);
		}
	}

	private <T> T load(String key, Supplier<T> loader) {
		T loaded = loader.get();
		count(key, "load");
		if (loaded != null) {
			put(key, loaded);
		}
		return loaded;
	}

	private <T> T get(String key, Class<T> type) {
		try {
			String json = redisTemplate.opsForValue().get(key);
			return json == null ? null : objectMapper.readValue(json, type);
		} catch (RuntimeException e) {
			log.warn("전시 목록 캐시 조회 실패, DB에서 읽는다: {}", key, e);
			return null;
		}
	}

	private void put(String key, Object value) {
		try {
			redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(value), ttl);
		} catch (RuntimeException e) {
			log.warn("전시 목록 캐시 저장 실패: {}", key, e);
		}
	}

	/** 락을 잡았으면 true, 남이 잡고 있으면 false, Redis 장애로 알 수 없으면 null. */
	private Boolean tryLock(String lockKey, String token) {
		try {
			return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(lockKey, token, lease));
		} catch (RuntimeException e) {
			log.warn("전시 목록 캐시 락 실패, 락 없이 DB에서 읽는다: {}", lockKey, e);
			return null;
		}
	}

	private void unlock(String lockKey, String token) {
		try {
			redisTemplate.execute(UNLOCK, List.of(lockKey), token);
		} catch (RuntimeException e) {
			log.warn("전시 목록 캐시 락 해제 실패, {} 뒤 만료된다: {}", lease, lockKey, e);
		}
	}

	private static void sleep(Duration duration) {
		try {
			Thread.sleep(duration);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void count(String key, String result) {
		String cache = key.startsWith(KEY_PREFIX) ? key.substring(KEY_PREFIX.length()) : key;
		meterRegistry.counter(METRIC, "cache", cache, "result", result).increment();
	}
}
