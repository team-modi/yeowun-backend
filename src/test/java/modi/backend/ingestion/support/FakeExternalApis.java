package modi.backend.ingestion.support;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreKeyword;
import modi.backend.domain.exhibition.genre.GenreProvider;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.domain.exhibition.hours.PlaceHoursData;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.domain.exhibition.hours.WeeklyOpeningHours;
import modi.backend.domain.exhibition.catalog.CatalogDetailData;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.data.CultureDetailPayload;
import modi.backend.ingestion.domain.data.PlaceHoursResult;
import modi.backend.ingestion.domain.external.CultureCatalogClient;
import modi.backend.ingestion.domain.external.CultureDetailClient;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.external.IngestionGenreClassifier;
import modi.backend.ingestion.domain.external.PlaceHoursClient;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.Lane;

/**
 * 테스트가 지정하는 결정적 외부 API(포트 목에 연결한다). "이 전시의 이 단계는 처음 k번 호출에 이렇게 실패"를 적어 두면 그대로 따른다.
 * 호출 수를 직접 세므로 재처리나 재지시와 상관없이 동작한다. 응답 값은 전시 id에서 결정적으로 만든다.
 *
 * <p>장르 분류 요청과 영업시간 요청에는 전시 id가 없다. 장르는 요청 본문의 제목("전시 &lt;id&gt;", 픽스처 규칙)에서 id를 읽고,
 * 영업시간은 "전시장 &lt;id&gt;"인 장소 이름에서 읽는다(그 밖의 이름은 장소 이름이 곧 키다).
 */
public class FakeExternalApis {

	public enum Kind {
		/** 다시 하면 나을 수 있는 실패(5xx, 시간 초과 같은). */
		RETRYABLE,
		/** 다시 해도 같은 실패(4xx 같은). */
		NON_RETRYABLE,
		/** 결과를 받기 전에 워커가 죽은 것처럼 예상 못 한 예외. 보고도 확인도 하지 않는다. */
		CRASH
	}

	private static final Pattern TITLE = Pattern.compile("제목: 전시 (\\S+)");
	private static final String PLACE_PREFIX = "전시장 ";

	private record Key(String externalId, StepType stepType) {
	}

	private record Plan(AtomicInteger remaining, Kind kind) {
	}

	private final Map<Key, Plan> plans = new ConcurrentHashMap<>();
	private final Map<Key, AtomicInteger> calls = new ConcurrentHashMap<>();
	private final Map<Key, Runnable> beforeCalls = new ConcurrentHashMap<>();
	private final Map<String, String> genreAnswers = new ConcurrentHashMap<>();
	private final AtomicInteger catalogCalls = new AtomicInteger();
	private final AtomicInteger catalogFailures = new AtomicInteger();
	private volatile Runnable beforeCatalogCall;
	private volatile List<CatalogExhibitionData> catalogAnswer;
	private volatile PlaceHoursVendor hoursVendor = PlaceHoursVendor.MOCK;
	private volatile boolean hoursFound = true;

	/** 포트 목이 이 대역을 따르게 한다. 목은 테스트마다 새로 초기화되므로 매번 부른다. */
	public void wire(CultureCatalogClient catalog, CultureDetailClient detail, IngestionGenreClassifier genre,
			PlaceHoursClient hours) {
		when(catalog.fetchAll()).thenAnswer(invocation -> catalog());
		when(detail.fetch(anyString())).thenAnswer(invocation -> detail(invocation.getArgument(0)));
		when(genre.classify(any())).thenAnswer(invocation -> genre(invocation.getArgument(0)));
		// 목은 기본 메서드도 가로채므로 차선을 받는 호출도 묶는다. OVERFLOW면 대체 공급자(OpenAI)가 답한 것으로 남긴다
		when(genre.classify(any(), any())).thenAnswer(invocation -> {
			GenreResult answer = genre(invocation.getArgument(0));
			return invocation.getArgument(1) == Lane.OVERFLOW
					? GenreResult.ai(answer.genreKeyword(), GenreProvider.OPENAI, null) : answer;
		});
		when(hours.fetch(any(), any())).thenAnswer(invocation -> hours(invocation.getArgument(0)));
		when(hours.vendor()).thenAnswer(invocation -> hoursVendor);
	}

	public void fail(String externalId, StepType stepType, int times, Kind kind) {
		plans.put(new Key(externalId, stepType), new Plan(new AtomicInteger(times), kind));
	}

	/** 이 전시의 이 단계를 부를 때마다 먼저 실행할 일(두 호출을 겹치게 붙드는 데 쓴다). */
	public void beforeCall(String externalId, StepType stepType, Runnable action) {
		beforeCalls.put(new Key(externalId, stepType), action);
	}

	/** 이 전시의 장르 분류 응답을 이 값으로 준다. */
	public void answerGenre(String externalId, String keyword) {
		genreAnswers.put(externalId, keyword);
	}

	/** 목록 API의 다음 times번 호출을 실패시킨다. */
	public void failCatalog(int times) {
		catalogFailures.set(times);
	}

	public void beforeCatalogCall(Runnable action) {
		beforeCatalogCall = action;
	}

	public void answerCatalog(List<CatalogExhibitionData> answer) {
		catalogAnswer = List.copyOf(answer);
	}

	/** 영업시간 공급자를 바꾼다(기본 mock). */
	public void hoursVendor(PlaceHoursVendor vendor) {
		hoursVendor = vendor;
	}

	/** 영업시간 조회가 장소를 찾지 못하게 한다. */
	public void hoursNotFound() {
		hoursFound = false;
	}

	public int catalogCalls() {
		return catalogCalls.get();
	}

	/** 외부 API를 부른 횟수(실패한 호출 포함). */
	public int callsOf(String externalId, StepType stepType) {
		AtomicInteger count = calls.get(new Key(externalId, stepType));
		return count == null ? 0 : count.get();
	}

	public void clear() {
		plans.clear();
		calls.clear();
		beforeCalls.clear();
		genreAnswers.clear();
		catalogCalls.set(0);
		catalogFailures.set(0);
		beforeCatalogCall = null;
		catalogAnswer = null;
		hoursVendor = PlaceHoursVendor.MOCK;
		hoursFound = true;
	}

	private List<CatalogExhibitionData> catalog() {
		catalogCalls.incrementAndGet();
		Runnable action = beforeCatalogCall;
		if (action != null) {
			action.run();
		}
		if (catalogFailures.get() > 0 && catalogFailures.getAndDecrement() > 0) {
			throw new ExternalApiException("planned catalog fault", true);
		}
		List<CatalogExhibitionData> answer = catalogAnswer;
		return answer == null ? List.of() : answer;
	}

	private CultureDetailPayload detail(String externalId) {
		check(externalId, StepType.DETAIL_COLLECTION);
		boolean free = Math.floorMod(externalId.hashCode(), 3) == 0;
		return new Detail(externalId, "전시 " + externalId, free ? "무료" : "10,000원",
				"<p>" + externalId + " 전시 설명</p>", "https://mock.example/exhibitions/" + externalId,
				"02-000-" + Math.floorMod(externalId.hashCode(), 10000), "https://mock.example/detail/" + externalId + ".jpg",
				"https://mock.example/places/" + externalId, "서울 종로구 " + externalId + "길 1");
	}

	private GenreResult genre(GenreClassificationRequest request) {
		Matcher title = TITLE.matcher(request.subject());
		String externalId = title.find() ? title.group(1) : "?";
		check(externalId, StepType.GENRE_CLASSIFICATION);
		List<String> genres = GenreKeyword.all();
		String keyword = genreAnswers.getOrDefault(externalId,
				genres.get(Math.floorMod(externalId.hashCode(), genres.size())));
		return GenreResult.mock(keyword);
	}

	private Optional<PlaceHoursResult> hours(String placeName) {
		String key = placeName != null && placeName.startsWith(PLACE_PREFIX)
				? placeName.substring(PLACE_PREFIX.length())
				: String.valueOf(placeName);
		check(key, StepType.HOURS_COLLECTION);
		if (!hoursFound) {
			return Optional.empty();
		}
		WeeklyOpeningHours.Builder week = WeeklyOpeningHours.builder();
		for (DayOfWeek day : new DayOfWeek[] {DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY,
				DayOfWeek.FRIDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY}) {
			week.add(day, LocalTime.of(10, 0), LocalTime.of(18, 0));
		}
		return Optional.of(new Hours(new PlaceHoursData(week.build())));
	}

	/** 호출을 세고, 남은 결함이 있으면 하나 쓰고 그 종류대로 던진다. */
	private void check(String externalId, StepType stepType) {
		Key key = new Key(externalId, stepType);
		calls.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
		Runnable action = beforeCalls.get(key);
		if (action != null) {
			action.run();
		}
		Plan plan = plans.get(key);
		if (plan == null || plan.remaining().getAndDecrement() <= 0) {
			return;
		}
		String message = "planned %s fault on %s %s".formatted(plan.kind(), externalId, stepType);
		throw switch (plan.kind()) {
			case RETRYABLE -> new ExternalApiException(message, true);
			case NON_RETRYABLE -> new ExternalApiException(message, false);
			case CRASH -> new IllegalStateException(message);
		};
	}

	/** 상세 응답 대역. 목록과 겹치는 필드는 비우고 상세에만 있는 필드를 채운다. */
	public record Detail(String seq, String title, String price, String contents1, String url, String phone,
			String imgUrl, String placeUrl, String placeAddr) implements CultureDetailPayload {

		public static Detail withPrice(String externalId, String price) {
			return new Detail(externalId, "전시 " + externalId, price, "설명", null, null, null, null, null);
		}

		public static Detail withPhone(String externalId, String phone) {
			return new Detail(externalId, "전시 " + externalId, "무료", "설명", null, phone, null, null, null);
		}

		@Override
		public String startDate() {
			return null;
		}

		@Override
		public String endDate() {
			return null;
		}

		@Override
		public String place() {
			return null;
		}

		@Override
		public String realmName() {
			return null;
		}

		@Override
		public String area() {
			return null;
		}

		@Override
		public String sigungu() {
			return null;
		}

		@Override
		public String gpsX() {
			return null;
		}

		@Override
		public String gpsY() {
			return null;
		}

		@Override
		public String placeSeq() {
			return null;
		}

		@Override
		public CatalogDetailData toDetail() {
			throw new UnsupportedOperationException("새 수집 경로는 스냅샷에서 정제한다");
		}
	}

	private record Hours(PlaceHoursData data) implements PlaceHoursResult {

		@Override
		public String placeId() {
			return null;
		}

		@Override
		public String displayNameText() {
			return null;
		}

		@Override
		public String formattedAddress() {
			return null;
		}

		@Override
		public String regularOpeningHoursJson() {
			return null;
		}
	}
}
