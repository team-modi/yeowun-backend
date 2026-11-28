package modi.backend.ingestion.domain.normalization;

import java.time.LocalDate;

import modi.backend.application.exhibition.contract.ExhibitionRegistration;
import modi.backend.domain.exhibition.catalog.ExhibitionCategory;
import modi.backend.domain.exhibition.catalog.ExhibitionRegion;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.snapshot.CultureDetailSnapshot;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.domain.snapshot.GenreSnapshot;
import modi.backend.ingestion.infra.culture.CultureFieldCodec;

/**
 * 정규화한 전시. 스냅샷 셋(목록, 상세, 장르)의 원문을 코어가 쓰는 값으로 다듬는다. 필드 매핑은 v1 어셈블러와 같다:
 * 목록분은 {@link CultureListSnapshot#toCatalogData()}로 타입을 되살리고, 상세분은 {@link CultureFieldCodec}으로 이스케이프를
 * 원복하고 설명은 평문을 뽑는다. 상세 링크는 목록분이 우선이고 없으면 상세 응답의 링크로 채운다.
 * 해석하지 못한 날짜는 null이고, 등록할 수 있는지는 {@link RegistrationSpecification}이 판정한다.
 */
public record NormalizedExhibition(String externalId, String title, String placeName, ExhibitionRegion region,
		String sigungu, Double gpsX, Double gpsY, LocalDate startDate, LocalDate endDate, ExhibitionCategory category,
		String posterUrl, String detailUrl, String serviceName, String price, String description, String imgUrl,
		String placeAddr, String placePhone, String placeUrl, GenreResult genre) {

	public static NormalizedExhibition from(CultureListSnapshot list, CultureDetailSnapshot detail,
			GenreSnapshot genre) {
		CatalogExhibitionData listed = list.toCatalogData();
		return new NormalizedExhibition(
				listed.externalId(),
				listed.title() == null ? "" : listed.title().trim(),
				listed.place(),
				listed.region(),
				listed.sigungu(),
				listed.gpsX(),
				listed.gpsY(),
				listed.startDate(),
				listed.endDate(),
				listed.category(),
				listed.posterUrl(),
				listed.detailUrl() != null ? listed.detailUrl() : CultureFieldCodec.blankToNull(detail.getUrl()),
				listed.serviceName(),
				CultureFieldCodec.decode(CultureFieldCodec.blankToNull(detail.getPrice())),
				CultureFieldCodec.decodeDescription(CultureFieldCodec.blankToNull(detail.getContents())),
				CultureFieldCodec.blankToNull(detail.getImgUrl()),
				CultureFieldCodec.decode(CultureFieldCodec.blankToNull(detail.getPlaceAddr())),
				CultureFieldCodec.decode(CultureFieldCodec.blankToNull(detail.getPhone())),
				CultureFieldCodec.blankToNull(detail.getPlaceUrl()),
				genre.toResult());
	}

	/** 코어 등록 계약의 입력으로 바꾼다. 등록 조건을 확인한 뒤에 부른다. */
	public ExhibitionRegistration toRegistration() {
		return new ExhibitionRegistration(externalId, title, placeName, region, sigungu, gpsX, gpsY, startDate, endDate,
				category, posterUrl, detailUrl, serviceName, price, description, imgUrl, placeAddr, placePhone, placeUrl,
				genre.genreKeyword(), genre.provider(), genre.model());
	}
}
