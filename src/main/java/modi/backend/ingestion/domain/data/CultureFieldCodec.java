package modi.backend.ingestion.domain.data;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import org.springframework.web.util.HtmlUtils;

import modi.backend.support.text.HtmlTextExtractor;

/**
 * 한눈에보는문화정보 응답 필드를 도메인 값으로 정제하는 <b>변환 규칙 모음</b>.
 *
 * <p>목록({@code KoreaCultureDto.Realm2ListResponse.Item})과 상세({@code KoreaCultureDto.Detail2Response.Item})가 <b>같은 규칙을
 * 공유</b>한다 — 각 record에 복사해 두면 "XML 이스케이프 원복" 같은 규칙이 두 벌이 되어 한쪽만 고치는 사고가 난다.
 *
 * <p>수집 도메인에 두는 이유: 상세 스냅샷은 벤더 표기를 그대로 담고(ADR-13), 그 값을 평문으로 바꾸는 일은 스냅샷을 읽는 도메인
 * (정규화, 장르와 영업시간 워커)과 응답 변환(infra)이 함께 한다. infra가 domain을 보는 방향이라 의존 방향이 맞다.
 * 다루는 대상이 <b>이 벤더의 표기</b>(YYYYMMDD 8자리, 워드프레스 블록 HTML)라 원천이 표기를 바꾸면 이 파일만 바뀐다.
 */
public final class CultureFieldCodec {

	private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.ofPattern("yyyyMMdd");

	private CultureFieldCodec() {
	}

	/** 빈 문자열·공백은 결측(null)으로 본다 — 원천이 값 없음을 빈 태그로 표현한다. */
	public static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.trim();
	}

	/**
	 * 공공데이터 원문이 XML-escape된 채로 내려오므로(예: {@code &lt;A Girl&gt;}), 사람이 읽을 텍스트 필드는
	 * 저장 전 원래 값으로 되돌린다. 의미를 바꾸는 가공이 아니라 소스가 이스케이프한 것을 원복하는 정규화다.
	 */
	public static String decode(String value) {
		// 모든 HTML4 명명·숫자 엔티티(&lt; &amp; &middot; &ndash; &#nnn; 등)를 스프링 표준 디코더로 일괄 처리한다.
		return value == null ? null : HtmlUtils.htmlUnescape(value);
	}

	/**
	 * {@code contents1}(설명)은 원천이 워드프레스 블록/HTML(예: {@code <!-- wp:paragraph --><p style="…">…</p>})로
	 * 내려주므로 {@link HtmlTextExtractor}로 태그를 벗겨 <b>읽기 좋은 평문</b>으로 만든다
	 * (최초 수집 파싱과 기존 데이터 재파싱이 같은 규칙을 공유한다).
	 */
	public static String decodeDescription(String value) {
		return HtmlTextExtractor.toPlainText(value);
	}

	/** YYYYMMDD 8자리만 파싱, 그 외·결측은 null. */
	public static LocalDate parseDate(String value) {
		String text = blankToNull(value);
		if (text == null || text.length() != 8) {
			return null;
		}
		try {
			return LocalDate.parse(text, YYYYMMDD);
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** 좌표 문자열 → Double. 결측·비수치는 null(좌표 없음과 0.0은 다르다). */
	public static Double parseCoordinate(String value) {
		String text = blankToNull(value);
		if (text == null) {
			return null;
		}
		try {
			return Double.parseDouble(text);
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
