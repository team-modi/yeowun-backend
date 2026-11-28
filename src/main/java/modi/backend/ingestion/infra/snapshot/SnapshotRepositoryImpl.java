package modi.backend.ingestion.infra.snapshot;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.domain.exhibition.hours.PlaceHoursStatus;
import modi.backend.domain.exhibition.hours.PlaceHoursVendor;
import modi.backend.ingestion.domain.data.CatalogExhibitionData;
import modi.backend.ingestion.domain.data.CultureDetailPayload;
import modi.backend.ingestion.domain.snapshot.CultureDetailSnapshot;
import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;
import modi.backend.ingestion.domain.snapshot.GenreSnapshot;
import modi.backend.ingestion.domain.snapshot.PlaceHoursSnapshot;
import modi.backend.ingestion.domain.snapshot.SnapshotRepository;

/**
 * 목록 스냅샷은 JPA, 상세와 장르와 영업시간은 JDBC로 쓴다. 표는 v1과 같다(목록, 상세, 장르)거나 새로 만든 것이다(영업시간).
 *
 * <p>상세, 장르, 영업시간은 메시지 버저닝 upsert다: 같은 전시가 이미 있으면 들어온 시도 번호가 저장된 것보다 클 때만 값을 바꾼다
 * ({@code update ... where attempt_no < ?}와 같은 뜻). 처음 쓰는 두 시도가 겹쳐도 한 문장이라 늦게 커밋되는 쪽이 앞선 쪽의
 * 커밋된 행을 보고 비교한다. INSERT IGNORE와 달리 길이 초과 같은 오류를 삼키지 않는다. MySQL은 ON DUPLICATE KEY UPDATE의 대입을
 * 왼쪽부터 하고 뒤의 식은 바뀐 값을 보므로 attempt_no는 맨 끝에서 바꾼다. v1이 쓴 행은 attempt_no가 0이라 첫 시도가 덮는다.
 *
 * <p>읽기는 원본 DB에서 한다. 운영은 readOnly 트랜잭션이 복제본으로 가는데, Spring Data의 조회 메서드는 트랜잭션 밖에서
 * 부르면 readOnly 트랜잭션을 연다. 방금 다른 단계가 커밋한 값을 읽어야 하므로 readOnly가 아닌 트랜잭션이나 JDBC로 읽는다.
 */
@Repository
public class SnapshotRepositoryImpl implements SnapshotRepository {

	private final CultureListSnapshotJpaRepository listJpaRepository;
	private final CultureDetailSnapshotJpaRepository detailJpaRepository;
	private final GenreSnapshotJpaRepository genreJpaRepository;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate primaryRead;

	public SnapshotRepositoryImpl(CultureListSnapshotJpaRepository listJpaRepository,
			CultureDetailSnapshotJpaRepository detailJpaRepository, GenreSnapshotJpaRepository genreJpaRepository,
			JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
		this.listJpaRepository = listJpaRepository;
		this.detailJpaRepository = detailJpaRepository;
		this.genreJpaRepository = genreJpaRepository;
		this.jdbc = jdbc;
		// readOnly 표시가 없는 짧은 트랜잭션: 라우팅이 원본으로 보낸다.
		this.primaryRead = new TransactionTemplate(transactionManager);
	}

	@Override
	public void saveList(CatalogExhibitionData listed, LocalDateTime now) {
		listJpaRepository.save(CultureListSnapshot.first(listed, now));
	}

	@Override
	public void updateList(CultureListSnapshot snapshot) {
		listJpaRepository.save(snapshot);
	}

	@Override
	public boolean existsList(String externalId) {
		Integer count = jdbc.queryForObject("select count(*) from culture_list_snapshot where external_id = ?",
				Integer.class, externalId);
		return count != null && count > 0;
	}

	@Override
	public Optional<CultureListSnapshot> findList(String externalId) {
		return primaryRead.execute(status -> listJpaRepository.findByExternalId(externalId));
	}

	@Override
	public void saveDetail(String externalId, int attemptNo, CultureDetailPayload detail) {
		jdbc.update("insert into culture_detail_snapshot (external_id, title, start_date, end_date, place, realm_name, "
				+ "area, sigungu, gps_x, gps_y, price, contents, url, phone, img_url, place_url, place_addr, place_seq, "
				+ "attempt_no) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) as incoming "
				+ newerAttemptWins("culture_detail_snapshot", "title", "start_date", "end_date", "place", "realm_name",
						"area", "sigungu", "gps_x", "gps_y", "price", "contents", "url", "phone", "img_url", "place_url",
						"place_addr", "place_seq"),
				externalId, detail.title(), detail.startDate(), detail.endDate(), detail.place(), detail.realmName(),
				detail.area(), detail.sigungu(), detail.gpsX(), detail.gpsY(), detail.price(), detail.contents1(),
				detail.url(), detail.phone(), detail.imgUrl(), detail.placeUrl(), detail.placeAddr(), detail.placeSeq(),
				attemptNo);
	}

	@Override
	public Optional<CultureDetailSnapshot> findDetail(String externalId) {
		return primaryRead.execute(status -> detailJpaRepository.findByExternalId(externalId));
	}

	@Override
	public void saveGenre(String externalId, int attemptNo, GenreResult genre, LocalDateTime classifiedAt) {
		jdbc.update("insert into genre_snapshot (external_id, genre_keyword, genre_provider, genre_model, classified_at, "
				+ "attempt_no) values (?, ?, ?, ?, ?, ?) as incoming "
				+ newerAttemptWins("genre_snapshot", "genre_keyword", "genre_provider", "genre_model", "classified_at"),
				externalId, genre.genreKeyword(), genre.provider().name(), genre.model(), classifiedAt, attemptNo);
	}

	@Override
	public Optional<GenreSnapshot> findGenre(String externalId) {
		return primaryRead.execute(status -> genreJpaRepository.findByExternalId(externalId));
	}

	@Override
	public void saveHours(PlaceHoursSnapshot snapshot) {
		jdbc.update("insert into place_hours_snapshot (external_id, attempt_no, outcome, vendor, place_id, display_name, "
				+ "formatted_address, regular_opening_hours, opening_hours_text, hours_status, collected_at) "
				+ "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) as incoming "
				+ newerAttemptWins("place_hours_snapshot", "outcome", "vendor", "place_id", "display_name",
						"formatted_address", "regular_opening_hours", "opening_hours_text", "hours_status", "collected_at"),
				snapshot.externalId(), snapshot.attemptNo(), snapshot.outcome().name(), nameOf(snapshot.vendor()),
				snapshot.placeId(), snapshot.displayName(), snapshot.formattedAddress(),
				snapshot.regularOpeningHoursJson(), snapshot.openingHoursText(), nameOf(snapshot.hoursStatus()),
				snapshot.collectedAt());
	}

	@Override
	public Optional<PlaceHoursSnapshot> findHours(String externalId) {
		List<PlaceHoursSnapshot> rows = jdbc.query("select attempt_no, outcome, vendor, place_id, display_name, "
				+ "formatted_address, regular_opening_hours, opening_hours_text, hours_status, collected_at "
				+ "from place_hours_snapshot where external_id = ?",
				(rs, row) -> new PlaceHoursSnapshot(externalId, rs.getInt(1),
						PlaceHoursSnapshot.Outcome.valueOf(rs.getString(2)),
						rs.getString(3) == null ? null : PlaceHoursVendor.valueOf(rs.getString(3)),
						rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
						rs.getString(9) == null ? null : PlaceHoursStatus.valueOf(rs.getString(9)),
						rs.getObject(10, LocalDateTime.class)),
				externalId);
		return rows.stream().findFirst();
	}

	/** 들어온 시도 번호가 더 클 때만 열마다 들어온 값으로 바꾸고, attempt_no는 마지막에 바꾼다. */
	private static String newerAttemptWins(String table, String... columns) {
		StringBuilder sql = new StringBuilder("on duplicate key update ");
		for (String column : columns) {
			sql.append(column).append(" = if(incoming.attempt_no > ").append(table).append(".attempt_no, incoming.")
					.append(column).append(", ").append(table).append('.').append(column).append("), ");
		}
		return sql.append("attempt_no = greatest(").append(table).append(".attempt_no, incoming.attempt_no)").toString();
	}

	private static String nameOf(Enum<?> value) {
		return value == null ? null : value.name();
	}
}
