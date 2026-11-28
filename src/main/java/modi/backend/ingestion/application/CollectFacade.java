package modi.backend.ingestion.application;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.domain.collect.CollectClaim;
import modi.backend.ingestion.domain.collect.CollectService;
import modi.backend.ingestion.domain.deadletter.DeadLetterMessage;
import modi.backend.ingestion.domain.deadletter.DeadLetterService;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.orchestration.IngestionOrchestrator;
import modi.backend.ingestion.support.OutsideTransaction;

/** 목록 수집 흐름: 오늘의 실행을 맡아 목록을 읽고, 전시마다 한 트랜잭션에서 목록 스냅샷 저장과 수집 시작을 묶는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectFacade {

	private final CollectService collectService;
	private final IngestionOrchestrator orchestrator;
	private final DeadLetterService deadLetterService;
	private final TransactionTemplate tx;
	private final Clock clock;

	/**
	 * 오늘의 목록 수집이 남았으면 맡아 실행한다. 맡아서 실행했으면(성공이든 실패든) true.
	 * 목록 API 호출이 트랜잭션 안에 들어가지 않게, 트랜잭션 안에서 부르면 거절한다.
	 */
	public boolean collectIfDue() {
		OutsideTransaction.require();
		LocalDateTime now = LocalDateTime.now(clock);
		if (!collectService.isStartTimePassed(now)) {
			return false;
		}
		CollectClaim claim = tx.execute(status -> {
			CollectClaim claimed = collectService.claimToday(now);
			if (claimed.isHalted()) {
				sendToDeadLetter(claimed, "LEASE_EXPIRED");
			}
			return claimed;
		});
		if (!claim.isClaimed()) {
			return false;
		}
		try {
			IngestionResult.Collected collected = collectCatalog();
			tx.executeWithoutResult(status -> collectService.complete(claim, collected.fetched(), collected.created(),
					collected.note(), LocalDateTime.now(clock)));
		} catch (RuntimeException failure) {
			log.warn("목록 수집에 실패했습니다. date={} attempt={}", claim.runDate(), claim.attemptNo(), failure);
			recordFailure(claim, String.valueOf(failure.getMessage()));
		}
		return true;
	}

	/** 관리자가 바로 실행한다(실행 기록과 상관없이). 트랜잭션 안에서 부르면 거절한다. */
	public IngestionResult.Collected collect() {
		OutsideTransaction.require();
		return collectCatalog();
	}

	/** 전시 하나의 수집을 시작한다. 새로 시작했으면 true. */
	public boolean register(CatalogExhibitionData listed) {
		try {
			return Boolean.TRUE.equals(tx.execute(status -> {
				LocalDateTime now = LocalDateTime.now(clock);
				if (!collectService.saveIfNew(listed, now)) {
					return false;
				}
				orchestrator.startIngestion(listed.externalId(), now);
				return true;
			}));
		} catch (DataIntegrityViolationException violation) {
			if (collectService.isCollected(listed.externalId())) {
				log.debug("다른 서버가 먼저 시작한 전시입니다. externalId={}", listed.externalId());
				return false;
			}
			throw violation;
		}
	}

	/** 목록을 받아 새 전시의 수집을 시작한다. 저장할 수 없는 전시 하나가 나머지를 막지 않게 하고, 무엇이 빠졌는지 남긴다. */
	private IngestionResult.Collected collectCatalog() {
		List<CatalogExhibitionData> listed = collectService.fetchCatalog();
		int created = 0;
		List<String> rejected = new ArrayList<>();
		for (CatalogExhibitionData exhibition : listed) {
			try {
				if (register(exhibition)) {
					created++;
				}
			} catch (DataIntegrityViolationException violation) {
				log.error("저장할 수 없는 전시라 건너뜁니다. externalId={}", exhibition.externalId(), violation);
				rejected.add(exhibition.externalId());
			}
		}
		log.info("목록 수집을 마쳤습니다. fetched={} created={} rejected={}", listed.size(), created, rejected);
		return new IngestionResult.Collected(listed.size(), created, rejected);
	}

	private void recordFailure(CollectClaim claim, String reason) {
		tx.executeWithoutResult(status -> {
			if (collectService.fail(claim, reason, LocalDateTime.now(clock))) {
				sendToDeadLetter(claim, reason);
			}
		});
	}

	private void sendToDeadLetter(CollectClaim claim, String reason) {
		deadLetterService.send(DeadLetterMessage.ofCollectRun(claim.runDate(), reason));
	}
}
