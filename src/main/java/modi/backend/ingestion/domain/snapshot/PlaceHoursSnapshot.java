package modi.backend.ingestion.domain.snapshot;

import java.time.LocalDateTime;

import modi.backend.domain.exhibition.hours.PlaceHoursStatus;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;

/**
 * 영업시간 단계의 결과(place_hours_snapshot 한 행). 구글 원문과, 정규화가 전시장에 반영할 값(표시 문자열, 상태)을 함께 둔다.
 * mock은 원문이 없고, 다음 단계가 바로 쓰는 값이라 정제 결과도 남긴다.
 *
 * @param vendor 호출한 공급자. 부르지 않은 EXISTING은 비어 있다
 * @param openingHoursText place_hours.formatted에 들어갈 값. 영업시간이 없으면 비어 있다
 * @param hoursStatus place_hours.status에 들어갈 값. FETCHED, NOT_FOUND일 때만 있다
 */
public record PlaceHoursSnapshot(String externalId, int attemptNo, Outcome outcome, PlaceHoursVendor vendor,
		String placeId, String displayName, String formattedAddress, String regularOpeningHoursJson,
		String openingHoursText, PlaceHoursStatus hoursStatus, LocalDateTime collectedAt) {

	public enum Outcome {
		/** 장소를 찾아 영업시간을 받았거나(없을 수도 있다) 찾은 결과를 받았다. */
		FETCHED,
		/** 장소를 찾지 못했다. */
		NOT_FOUND,
		/** 전시장에 영업시간이 이미 있어 부르지 않았다. 정규화는 반영하지 않는다(기존 값을 덮지 않음). */
		EXISTING,
		/** 다시 해도 같은 실패(키 오류 등)라 영업시간 없이 진행한다. 등록을 막지 않는다. */
		UNAVAILABLE
	}

	/** 정규화가 전시장에 반영할 결과인지. */
	public boolean isToApply() {
		return outcome == Outcome.FETCHED || outcome == Outcome.NOT_FOUND;
	}
}
