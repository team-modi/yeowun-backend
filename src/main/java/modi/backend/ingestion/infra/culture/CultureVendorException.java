package modi.backend.ingestion.infra.culture;

import modi.backend.domain.exhibition.catalog.ExhibitionErrorCode;
import modi.backend.support.error.CoreException;

/**
 * 문화정보원이 HTTP 200으로 알려 온 실패. 오류 코드와 메시지는 그대로 {@link ExhibitionErrorCode#EXTERNAL_API_UNAVAILABLE}이고,
 * 수집이 "다시 하면 나을 수 있는지"를 가를 수 있게 이유와 결과코드를 함께 싣는다(메시지 문구를 해석하지 않으려고).
 */
public class CultureVendorException extends CoreException {

	public enum Reason {
		/** 응답 본문이 없다. */
		NO_RESPONSE,
		/** 본문의 결과코드가 정상(00)이 아니다. */
		RESULT_CODE,
		/** 결과코드는 정상인데 상세 항목이 없다(목록 이후 원천에서 사라진 전시). */
		ITEM_MISSING
	}

	private final transient Reason reason;
	private final String resultCode;

	public CultureVendorException(Reason reason, String resultCode, String detail) {
		super(ExhibitionErrorCode.EXTERNAL_API_UNAVAILABLE, detail);
		this.reason = reason;
		this.resultCode = resultCode;
	}

	public Reason reason() {
		return reason;
	}

	/** 원문 결과코드. RESULT_CODE가 아니면 비어 있을 수 있다. */
	public String resultCode() {
		return resultCode;
	}
}
