package modi.backend.application.exhibition;

import static modi.backend.ingestion.domain.step.StepType.DETAIL_COLLECTION;
import static modi.backend.ingestion.support.IngestionFixtures.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.domain.exhibition.catalog.ExhibitionRepository;
import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.infra.snapshot.CultureListSnapshotJpaRepository;
import modi.backend.ingestion.support.FakeExternalApis;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/**
 * 벤더층 <b>목록 원본 적재</b> 통합 검증. 목록 수집은 원천이 준 목록 행을 목록 스냅샷({@code culture_list_snapshot})에
 * 그대로 남기고, 그 뒤 단계(상세, 장르와 영업시간, 정규화 및 저장)가 등록을 맡는다.
 * <p>
 * 이 적재는 <b>읽기를 바꾸지 않으므로</b> 다른 테스트에 보이지 않는다 — 원본 적재가 통째로 no-op가 돼도 응답은 그대로다.
 * 함께 지키는 것: 뒤 단계의 실패나 등록 거절이 <b>목록 원본을 지우지 않는다</b>(층이 서로를 막지 않는다).
 * 그래서 매 경로에서 벤더층과 도메인층을 함께 단언한다.
 */
class CultureVendorArchiveTest extends IngestionIntegrationTest {

	private static final AtomicInteger SEQ = new AtomicInteger(1);

	@Autowired
	CollectFacade collect;

	@Autowired
	IngestionDriver driver;

	@Autowired
	ExhibitionRepository exhibitionRepository;

	@Autowired
	CultureListSnapshotJpaRepository cultureListSnapshotRepository;

	@Test
	@DisplayName("목록 수집 — 목록 원본이 벤더층에 적재되고, 단계를 다 마치면 전시가 등록된다")
	void collect_목록원본_적재() {
		String externalId = nextId();
		faults.answerCatalog(List.of(listData(externalId, "원본 적재 전시")));

		collect.collect();

		// 벤더층 — CatalogExhibitionData가 그대로 적재된다(별도 verbatim 어휘 없음).
		CultureListSnapshot row = listRow(externalId);
		assertThat(row.getTitle()).isEqualTo("원본 적재 전시");
		assertThat(row.getPlace()).isEqualTo("시립미술관");
		assertThat(row.getFirstSeenAt()).isNotNull();
		assertThat(row.getLastSeenAt()).isEqualTo(row.getFirstSeenAt());

		driver.runUntilQuiet();

		// 도메인층 — 단계를 다 마치면 전시가 나타난다.
		assertThat(exhibitionRepository.findByExternalId(externalId)).isPresent();
	}

	@Test
	@DisplayName("다시 수집 — 원천이 값을 바꿔 보내도 행을 늘리지 않고 처음 적재한 행을 그대로 둔다(새 전시만 쓴다)")
	void collect_재수집_첫행유지() {
		String externalId = nextId();
		faults.answerCatalog(List.of(listData(externalId, "처음 제목")));
		collect.collect();
		CultureListSnapshot first = listRow(externalId);
		LocalDateTime firstSeen = first.getFirstSeenAt();

		faults.answerCatalog(List.of(listData(externalId, "원천이 고친 제목")));

		assertThat(collect.collect().created()).isZero();
		CultureListSnapshot row = listRow(externalId); // 조회 자체가 UK 1행을 전제한다(2행이면 여기서 깨진다)
		assertThat(row.getId()).isEqualTo(first.getId());
		assertThat(row.getFirstSeenAt()).isEqualTo(firstSeen);
		assertThat(row.getTitle()).isEqualTo("처음 제목");
	}

	@Test
	@DisplayName("기간이 뒤집혀 등록될 수 없는 전시는 수집을 시작하지 않지만 목록 원본은 남긴다(원본은 도메인 유효성과 무관하다)")
	void collect_기간불량도_원본은_적재() {
		String externalId = nextId();
		LocalDate today = LocalDate.now();
		// 종료일 < 시작일 — 도메인 불변식 위반이라 등록될 수 없어 수집을 시작하지 않는다(외부 호출 0, v1과 같음).
		faults.answerCatalog(List.of(new CatalogExhibitionData(externalId, "역전 기간 전시", "장소", today,
				today.minusDays(1), ExhibitionRegion.SEOUL, ExhibitionCategory.PAINTING, null, null, "기관", null, null,
				null, "전시", "서울")));

		collect.collect();
		driver.runUntilQuiet();

		assertThat(jdbc.queryForObject("select count(*) from exhibition_ingestion where external_id = ?", Integer.class,
				externalId)).isZero(); // 수집을 시작하지 않는다
		assertThat(exhibitionRepository.findByExternalId(externalId)).isEmpty(); // 도메인은 등록하지 않는다
		assertThat(listRow(externalId).getTitle()).isEqualTo("역전 기간 전시"); // 원천이 뭐라고 했는지는 남는다
	}

	@Test
	@DisplayName("상세 조회가 다시 해도 같은 실패면 상세 단계는 중단되고, 목록 원본은 남고 전시는 등록되지 않는다")
	void collect_상세영구실패_목록원본은_남음() {
		String externalId = nextId();
		faults.answerCatalog(List.of(listData(externalId, "상세 없는 전시")));
		faults.fail(externalId, DETAIL_COLLECTION, 1, FakeExternalApis.Kind.NON_RETRYABLE);

		collect.collect();
		driver.runUntilQuiet();

		assertThat(status(jdbc, externalId, DETAIL_COLLECTION)).isEqualTo("HALTED");
		assertThat(listRow(externalId).getTitle()).isEqualTo("상세 없는 전시");
		assertThat(exhibitionRepository.findByExternalId(externalId)).isEmpty();
	}

	@Test
	@DisplayName("상세 호출 실패 — 상세 단계가 재시도를 기다리고, 전시는 아직 나타나지 않으며, 목록 원본은 남는다")
	void collect_상세실패_재시도대기() {
		String externalId = nextId();
		faults.answerCatalog(List.of(listData(externalId, "상세 실패 전시")));
		faults.fail(externalId, DETAIL_COLLECTION, 1, FakeExternalApis.Kind.RETRYABLE);

		collect.collect();
		driver.runUntilQuiet(); // 시계를 돌리지 않으니 재시도 시각 전에서 멈춘다

		assertThat(status(jdbc, externalId, DETAIL_COLLECTION)).isEqualTo("RETRY_WAITING");
		assertThat(exhibitionRepository.findByExternalId(externalId)).isEmpty();
		assertThat(listRow(externalId).getTitle()).isEqualTo("상세 실패 전시");
	}

	private String nextId() {
		return "VENDOR-" + SEQ.getAndIncrement();
	}

	/** 목록 수집 1건 — 벤더 스냅샷도 이 record에서 적재된다(별도 verbatim 어휘 없음). */
	private CatalogExhibitionData listData(String externalId, String title) {
		LocalDate today = LocalDate.now();
		return new CatalogExhibitionData(externalId, title, "시립미술관", today.minusDays(1), today.plusDays(10),
				ExhibitionRegion.SEOUL, ExhibitionCategory.PAINTING, null, null, "기관", null, null, null, "전시",
				"서울");
	}

	private CultureListSnapshot listRow(String externalId) {
		return cultureListSnapshotRepository.findByExternalId(externalId).orElseThrow();
	}
}
