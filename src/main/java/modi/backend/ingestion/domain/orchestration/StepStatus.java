package modi.backend.ingestion.domain.orchestration;

/**
 * 단계의 상태.
 *
 * <ul>
 *   <li>PENDING(대기): 아직 지시하지 않음. next_check_at이 있으면 의존이 끝나 지시 자리를 기다리는 중</li>
 *   <li>DISPATCHED(지시됨): 커맨드를 보냄. next_check_at이 응답 기한</li>
 *   <li>RETRY_WAITING(재시도 대기): 재시도 가능한 실패. next_check_at이 재시도 시각</li>
 *   <li>COMPLETED(완료): 성공 보고를 받음</li>
 *   <li>HALTED(중단): 시도 상한 소진이나 다시 해도 같은 실패. 재처리로만 되살아남(늦은 성공도 받음)</li>
 * </ul>
 */
public enum StepStatus {
	PENDING,
	DISPATCHED,
	RETRY_WAITING,
	COMPLETED,
	HALTED
}
