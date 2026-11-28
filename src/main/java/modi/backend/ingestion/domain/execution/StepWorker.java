package modi.backend.ingestion.domain.execution;

import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepType;

/**
 * 단계 하나를 맡는 워커. 단계 종류마다 구현이 하나 있고, 실행기({@link StepExecutor})가 골라 부른다.
 *
 * <p>일을 둘로 나눈다. 이 순서와 트랜잭션 경계, 중복 확인(메시지 ID 처리 이력), 성공과 실패 보고는 실행기와 파사드가 한 곳에서 맡는다.
 * <ol>
 *   <li>{@link #perform}: 트랜잭션 밖. 입력을 모으고 외부 API를 부른다(오래 걸리거나 멈출 수 있는 일). 외부 API 호출은
 *       {@link ExternalApiCalls}로 감싸 요청 기록을 먼저 남긴다</li>
 *   <li>{@link #saveSnapshot}: 트랜잭션 안. 얻은 값을 스냅샷이나 코어에 쓴다. 처리 이력과 성공 보고가 같은 트랜잭션에 묶인다</li>
 * </ol>
 *
 * <p>실패는 예외로 알린다: 외부 API 실패는 {@code ExternalApiException}, 우리 쪽 판단(등록 조건 미충족, 스냅샷 결손)은
 * {@link StepRejectedException}.
 * 워커는 단계 상태 테이블을 모르고 재시도도 판단하지 않는다.
 *
 * @param <T> perform이 saveSnapshot으로 넘기는 값
 */
public interface StepWorker<T> {

	StepType stepType();

	T perform(StepCommand command, ExternalApiCalls calls);

	void saveSnapshot(StepCommand command, T performed);
}
