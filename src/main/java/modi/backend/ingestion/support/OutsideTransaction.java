package modi.backend.ingestion.support;

import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 외부 API를 부르는 진입점이 트랜잭션 안에서 불리지 않게 막는다.
 *
 * <p>{@code @Transactional(propagation = NEVER)}를 쓰지 않는 이유: 트랜잭션은 열지 않지만 동기화 범위를 연다. 그 안에서
 * 트랜잭션 없이 조회하면 빌린 커넥션이 메서드가 끝날 때까지 묶여, 외부 API를 기다리는 동안 커넥션을 쥔다.
 */
public final class OutsideTransaction {

	private OutsideTransaction() {
	}

	public static void require() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalTransactionStateException("외부 API를 부르는 일은 트랜잭션 밖에서 시작해야 합니다");
		}
	}
}
