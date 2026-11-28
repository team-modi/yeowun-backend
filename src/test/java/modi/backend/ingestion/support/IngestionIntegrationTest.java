package modi.backend.ingestion.support;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import modi.backend.TestcontainersConfiguration;
import modi.backend.domain.exhibition.genre.GenreClassifier;
import modi.backend.ingestion.domain.external.CultureCatalogClient;
import modi.backend.ingestion.domain.external.CultureDetailClient;
import modi.backend.ingestion.domain.external.PlaceHoursClient;
import modi.backend.ingestion.event.ExhibitionRegistered;
import modi.backend.ingestion.messaging.OutboxAppender;
import modi.backend.ingestion.messaging.StreamName;

/**
 * 새 수집 경로의 통합 테스트 바탕. 배달 루프를 꺼서(auto-delivery=false) 테스트가 릴레이, 소비, 시간 점검을 직접 민다.
 *
 * <ul>
 *   <li>MySQL과 Redis는 스위트가 공유하는 컨테이너다. 그래서 다 비우지 않고 이 경로가 쓰는 것만 비운다: 새 표, 재사용하는 스냅샷 표,
 *       이 경로가 등록한 코어 전시(목록 스냅샷에 있는 전시)와 그 전시장, {@code collect.} 스트림</li>
 *   <li>외부 API는 포트 목을 {@link FakeExternalApis}에 연결한다. 어댑터의 예외 번역은 따로 시험한다</li>
 *   <li>시계는 앞으로 돌릴 수 있는 {@link MutableClock}이다</li>
 * </ul>
 */
@SpringBootTest(properties = {"app.ingestion.messaging.auto-delivery=false",
		"app.ingestion.backoff.jitter-ratio=0", "app.ingestion.collect.backoff.jitter-ratio=0",
		"app.ingestion.messaging.consumer.command-read-count=50",
		"app.ingestion.messaging.consumer.result-read-count=50"})
@Import({TestcontainersConfiguration.class, IngestionIntegrationTest.TestBeans.class})
public abstract class IngestionIntegrationTest {

	private static final List<String> PATH_TABLES = List.of("exhibition_ingestion", "ingestion_step",
			"ingestion_step_history", "outbox", "dead_letter", "collect_run", "processed_message",
			"external_api_request", "place_hours_snapshot");
	private static final List<String> SNAPSHOT_TABLES = List.of("culture_list_snapshot", "culture_detail_snapshot",
			"genre_snapshot");

	@Autowired
	protected JdbcTemplate jdbc;

	@Autowired
	protected StringRedisTemplate redis;

	@Autowired
	protected MutableClock clock;

	@Autowired
	protected OutboxHook outboxHook;

	@Autowired
	protected RegisteredEvents registeredEvents;

	@MockitoBean
	protected CultureCatalogClient catalogClient;

	@MockitoBean
	protected CultureDetailClient detailClient;

	@MockitoBean
	protected PlaceHoursClient hoursClient;

	@MockitoBean(name = "ingestionGenreClassifier")
	protected GenreClassifier genreClassifier;

	protected final FakeExternalApis faults = new FakeExternalApis();

	@BeforeEach
	void cleanState() {
		removeRegisteredCoreRows();
		PATH_TABLES.forEach(table -> jdbc.execute("delete from " + table));
		SNAPSHOT_TABLES.forEach(table -> jdbc.execute("delete from " + table));
		jdbc.update("delete from external_api_call_log where source = 'INGESTION'");
		deleteStreams();
		clock.reset();
		registeredEvents.clear();
		outboxHook.clear();
		faults.clear();
		faults.wire(catalogClient, detailClient, genreClassifier, hoursClient);
		afterClean();
	}

	/** 비운 뒤 하위 테스트가 준비할 것(컨슈머 그룹 생성 등). */
	protected void afterClean() {
	}

	/** 릴레이가 발행한 뒤 SENT 표시 전에 죽은 것처럼, 그 큐로 나간 메시지를 모두 한 번 더 보내게 한다. */
	protected void duplicateRecords(StreamName stream) {
		jdbc.update("update outbox set status = 'PENDING' where stream = ?", stream.key());
	}

	/** 이 경로가 등록한 코어 전시(목록 스냅샷에 있는 전시)와, 그 전시만 쓰던 전시장과 영업시간을 지운다. */
	private void removeRegisteredCoreRows() {
		for (String satellite : List.of("exhibition_detail", "exhibition_genre", "exhibition_artists")) {
			jdbc.update("delete s from " + satellite + " s join exhibitions e on e.id = s.exhibition_id "
					+ "join culture_list_snapshot l on l.external_id = e.external_id");
		}
		jdbc.update("delete e from exhibitions e join culture_list_snapshot l on l.external_id = e.external_id");
		String unusedPlaces = "p.name in (select place from culture_list_snapshot) "
				+ "and not exists (select 1 from exhibitions e where e.exhibition_place_id = p.id)";
		jdbc.update("delete h from place_hours h join exhibition_place p on p.id = h.exhibition_place_id where "
				+ unusedPlaces);
		jdbc.update("delete p from exhibition_place p where " + unusedPlaces);
	}

	private void deleteStreams() {
		Set<String> keys = redis.execute(connection -> {
			Set<String> found = new java.util.HashSet<>();
			try (var cursor = connection.keyCommands()
					.scan(ScanOptions.scanOptions().match("collect.*").count(1000).build())) {
				cursor.forEachRemaining(key -> found.add(new String(key)));
			}
			return found;
		}, true);
		if (keys != null && !keys.isEmpty()) {
			redis.delete(keys);
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	public static class TestBeans {

		@Bean
		MutableClock mutableClock() {
			return new MutableClock();
		}

		@Bean
		@Primary
		Clock testClock(MutableClock mutableClock) {
			return mutableClock;
		}

		@Bean
		RegisteredEvents registeredEvents() {
			return new RegisteredEvents();
		}

		@Bean
		OutboxHook outboxHook() {
			return new OutboxHook();
		}
	}

	/** outbox에 쓴 직후(커밋 전) 실행할 일. 트랜잭션을 붙들어 두는 테스트가 쓴다. */
	public static class OutboxHook {

		private volatile Consumer<OutboxAppender.OutboxAppended> action;

		public void onAppend(Consumer<OutboxAppender.OutboxAppended> action) {
			this.action = action;
		}

		public void clear() {
			action = null;
		}

		@EventListener
		void appended(OutboxAppender.OutboxAppended event) {
			Consumer<OutboxAppender.OutboxAppended> current = action;
			if (current != null) {
				current.accept(event);
			}
		}
	}

	/** 등록 이벤트를 받는 또 하나의 리스너(테스트가 더한 후속 처리). */
	public static class RegisteredEvents {

		private final List<String> externalIds = new CopyOnWriteArrayList<>();

		@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
		void registered(ExhibitionRegistered event) {
			externalIds.add(event.externalId());
		}

		public List<String> externalIds() {
			return externalIds;
		}

		public void clear() {
			externalIds.clear();
		}
	}
}
