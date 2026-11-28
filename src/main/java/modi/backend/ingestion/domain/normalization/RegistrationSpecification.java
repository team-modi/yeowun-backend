package modi.backend.ingestion.domain.normalization;

import java.util.EnumSet;
import java.util.Set;

/**
 * 코어에 등록할 수 있는 전시의 조건(명세). 순수 계산이고, 만족하지 않는 이유를 모두 낸다.
 * 조건은 v1과 같다: 제목과 장소 이름이 있고 기간이 뒤집히지 않았을 것. 날짜가 비면 코어가 미정 기간으로 받는다.
 */
public final class RegistrationSpecification {

	private RegistrationSpecification() {
	}

	public static Set<RejectionReason> unsatisfiedReasons(NormalizedExhibition exhibition) {
		Set<RejectionReason> reasons = EnumSet.noneOf(RejectionReason.class);
		if (exhibition.title().isBlank()) {
			reasons.add(RejectionReason.TITLE_BLANK);
		}
		if (exhibition.placeName() == null || exhibition.placeName().isBlank()) {
			reasons.add(RejectionReason.PLACE_BLANK);
		}
		if (exhibition.startDate() != null && exhibition.endDate() != null
				&& exhibition.endDate().isBefore(exhibition.startDate())) {
			reasons.add(RejectionReason.PERIOD_REVERSED);
		}
		return reasons;
	}
}
