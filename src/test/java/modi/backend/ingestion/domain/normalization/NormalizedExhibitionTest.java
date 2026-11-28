package modi.backend.ingestion.domain.normalization;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Set;

import org.junit.jupiter.api.Test;

import modi.backend.application.exhibition.contract.ExhibitionRegistration;
import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.domain.exhibition.genre.GenreProvider;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.snapshot.CultureDetailSnapshot;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.domain.snapshot.GenreSnapshot;
import modi.backend.ingestion.support.FakeExternalApis;

/** 스냅샷 셋을 코어 등록 입력으로 다듬는 규칙(v1 어셈블러와 같은 매핑)과 등록 조건. */
class NormalizedExhibitionTest {

	private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 25, 1, 0);

	@Test
	void normalizesSnapshotsIntoTheCoreRegistration() {
		ExhibitionRegistration registration = normalized(" 전시 A ", "전시장 1", LocalDate.of(2026, 11, 1),
				LocalDate.of(2026, 12, 31), null).toRegistration();

		assertThat(registration.title()).isEqualTo("전시 A");
		assertThat(registration.placeName()).isEqualTo("전시장 1");
		assertThat(registration.region()).isEqualTo(ExhibitionRegion.SEOUL);
		assertThat(registration.gpsX()).isEqualTo(126.9);
		assertThat(registration.startDate()).isEqualTo(LocalDate.of(2026, 11, 1));
		assertThat(registration.category()).isEqualTo(ExhibitionCategory.PAINTING);
		assertThat(registration.price()).as("이스케이프를 원복한다").isEqualTo("성인 <10,000원>");
		assertThat(registration.description()).as("HTML에서 평문을 뽑는다").isEqualTo("설명");
		assertThat(registration.placeAddr()).isEqualTo("서울 종로구");
		assertThat(registration.detailUrl()).as("목록에 링크가 없으면 상세의 링크로 채운다")
				.isEqualTo("https://detail.example/A1");
		assertThat(registration.genreKeyword()).isEqualTo("사진");
		assertThat(registration.genreProvider()).isEqualTo(GenreProvider.MOCK);
	}

	@Test
	void listLinkWins_overTheDetailLink() {
		assertThat(normalized("전시 A", "전시장 1", null, null, "https://list.example/A1").toRegistration().detailUrl())
				.isEqualTo("https://list.example/A1");
	}

	@Test
	void satisfiedWhenTitleAndPlaceExist_evenWithoutDates() {
		// v1과 같은 조건: 날짜가 비면 코어가 미정 기간으로 받는다.
		assertThat(reasons(normalized("전시 A", "전시장 1", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 31), null)))
				.isEmpty();
		assertThat(reasons(normalized("전시 A", "전시장 1", null, null, null))).isEmpty();
	}

	@Test
	void reportsEveryUnsatisfiedReason() {
		assertThat(reasons(normalized(" ", "전시장 1", null, null, null))).containsExactly(RejectionReason.TITLE_BLANK);
		assertThat(reasons(normalized(null, " ", null, null, null)))
				.containsExactlyInAnyOrder(RejectionReason.TITLE_BLANK, RejectionReason.PLACE_BLANK);
		assertThat(reasons(normalized("전시 A", "전시장 1", LocalDate.of(2026, 12, 31), LocalDate.of(2026, 11, 1), null)))
				.containsExactly(RejectionReason.PERIOD_REVERSED);
	}

	private static Set<RejectionReason> reasons(NormalizedExhibition exhibition) {
		return RegistrationSpecification.unsatisfiedReasons(exhibition);
	}

	private static NormalizedExhibition normalized(String title, String place, LocalDate start, LocalDate end,
			String listDetailUrl) {
		CatalogExhibitionData listed = new CatalogExhibitionData("A1", title, place, start, end, ExhibitionRegion.SEOUL,
				ExhibitionCategory.PAINTING, null, listDetailUrl, "전시", 126.9, null, "종로구", "미술", "서울");
		FakeExternalApis.Detail detail = new FakeExternalApis.Detail("A1", title, "성인 &lt;10,000원&gt;",
				"<!-- wp:paragraph --><p>설명</p>", "https://detail.example/A1", null, null, null, "서울 종로구");
		return NormalizedExhibition.from(CultureListSnapshot.first(listed, NOW), CultureDetailSnapshot.first("A1", detail),
				GenreSnapshot.first("A1", GenreResult.mock("사진"), NOW));
	}
}
