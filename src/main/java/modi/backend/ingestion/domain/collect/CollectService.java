package modi.backend.ingestion.domain.collect;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.external.CultureCatalogClient;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;

/**
 * 목록 수집. 수집의 입구이고 단계가 아니다. 문화포털 목록을 읽어 새 전시만 목록 스냅샷에 쓴다.
 * 이미 있는 전시는 건너뛴다(재수집 갱신은 비목표, 기간이 뒤집혀 시작하지 않은 전시를 원천이 고친 때만 예외).
 */
@Service
@RequiredArgsConstructor
public class CollectService {

	private final CultureCatalogClient catalogClient;
	private final SnapshotRepository snapshots;
	private final CollectRunRepository runs;
	private final CollectPolicy policy;

	public List<CatalogExhibitionData> fetchCatalog() {
		return catalogClient.fetchAll();
	}

	/**
	 * 목록 행을 받아들인다. 수집을 시작할 전시면 true. 서버 두 대가 같은 전시를 동시에 쓰면 UK(external_id)가 하나만 남긴다.
	 *
	 * <ul>
	 *   <li>처음 본 전시는 목록 스냅샷에 쓴다. 기간이 뒤집혀 있으면(시작 > 종료) 원본만 남기고 시작하지 않는다
	 *       (등록될 수 없는 전시에 외부 API를 부르지 않는다, v1과 같음)</li>
	 *   <li>기간이 뒤집혀 있어 시작하지 않은 전시를 원천이 고쳐 보내면 원본을 고친 값으로 바꾸고 시작한다</li>
	 *   <li>그 밖에 이미 본 전시는 건드리지 않는다(재수집 갱신은 비목표). 목록 스냅샷은 v1과 같은 표라 v1이 이미 본 전시도
	 *       "이미 있음"이다(첫 배포 때 다시 시작하지 않는다)</li>
	 * </ul>
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean admit(CatalogExhibitionData listed, LocalDateTime now) {
		Optional<CultureListSnapshot> saved = snapshots.findList(listed.externalId());
		if (saved.isEmpty()) {
			snapshots.saveList(listed, now);
			return listed.hasValidPeriod();
		}
		CultureListSnapshot snapshot = saved.get();
		if (snapshot.toCatalogData().hasValidPeriod() || !listed.hasValidPeriod()) {
			return false;
		}
		snapshot.seenAgain(listed, now);
		snapshots.updateList(snapshot);
		return true;
	}

	/** 이미 목록 스냅샷이 있는 전시인지. 다른 서버가 방금 커밋한 행을 봐야 해서 원본 DB에서 읽는다. */
	public boolean isCollected(String externalId) {
		return snapshots.existsList(externalId);
	}

	/** 오늘의 수집을 시작할 시각이 지났는지. */
	@Transactional(propagation = Propagation.SUPPORTS)
	public boolean isStartTimePassed(LocalDateTime now) {
		return !now.toLocalTime().isBefore(policy.startAt());
	}

	/** 오늘의 실행을 맡는다. 두 서버가 함께 불러도 실행 기록을 잠가 하나만 맡는다. */
	@Transactional(propagation = Propagation.MANDATORY)
	public CollectClaim claimToday(LocalDateTime now) {
		LocalDate today = now.toLocalDate();
		runs.openIfAbsent(today);
		CollectRun run = runs.findForUpdate(today).orElseThrow();
		return new CollectClaim(run.claim(now, policy), today, run.getAttemptCount());
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void complete(CollectClaim claim, int fetched, int created, String note, LocalDateTime now) {
		runs.findForUpdate(claim.runDate()).orElseThrow().complete(claim.attemptNo(), fetched, created, note, now);
	}

	/** 실패를 남긴다. 시도 상한을 넘겨 중단됐으면 true. */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean fail(CollectClaim claim, String reason, LocalDateTime now) {
		return runs.findForUpdate(claim.runDate()).orElseThrow().fail(claim.attemptNo(), reason, now, policy);
	}

	/** 재처리: 중단된 실행을 대기로 되돌린다. 중단된 것이 아니면 false. */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean reopen(LocalDate runDate) {
		return runs.findForUpdate(runDate).map(CollectRun::reopen).orElse(false);
	}
}
