package modi.backend.ingestion.domain.execution;

/** 외부 API가 아니라 우리 쪽 판단으로 단계를 실패시킨다(등록 조건 미충족, 스냅샷 결손). 다시 시도해도 풀리지 않는다. */
public class StepRejectedException extends RuntimeException {

	public StepRejectedException(String message) {
		super(message);
	}
}
