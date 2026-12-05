package modi.backend.ingestion.domain.throttle;

import java.util.Optional;

/**
 * 한 (큐, 그룹)의 워커가 커맨드를 읽기 전에 허가를 청하는 곳. 허가 한 장이 외부 API 분류 한 번이다.
 *
 * <p>워커는 허가를 먼저 받고 나서 커맨드를 읽는다. 기다리는 동안 커맨드는 큐에 남아 있어서 미확인 목록(PEL)에 들어가지 않고,
 * 넘겨받기(reclaim-idle)에 걸려 다른 워커가 같은 커맨드를 또 부르는 일이 없다.
 */
public interface PermitGate {

	/**
	 * 허가를 한 번 청한다. 한 번에 기다리는 시간은 정책의 waitChunk 이하라, 호출한 쪽은 빈 값을 받으면 종료 여부를 확인하고 다시 청한다.
	 *
	 * @param consumer 청하는 워커의 컨슈머 이름
	 * @return 허가를 받으면 PRIMARY, 마감이 지나 허가 없이 가기로 하면 OVERFLOW, 아직 없으면 빈 값
	 */
	Optional<Lane> acquire(String consumer);
}
