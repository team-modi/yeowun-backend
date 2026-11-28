-- 스냅샷에 시도 번호를 더하고 영업시간 단계의 스냅샷 표를 만든다. 기존 행은 그대로 둔다(열 추가만).
--
-- attempt_no: 같은 전시를 다시 지시했을 때(새 메시지) 저장된 시도 번호보다 큰 시도의 값만 받는다.
--   기존 행(v1이 쓴 원장)은 기본값 0이라 새 경로의 첫 시도(1)가 덮는다.
--   v1 엔티티는 이 열을 매핑하지 않아도 ddl-auto validate를 통과하고, v1의 INSERT는 기본값 0을 받는다.
alter table culture_detail_snapshot add column attempt_no int not null default 0;
alter table genre_snapshot add column attempt_no int not null default 0;

-- 영업시간 단계(상세 → 장르와 영업시간 동시 → 정규화 및 저장)의 결과. 전시마다 한 행, 시도 번호가 큰 쪽이 남는다.
--   outcome: FETCHED(조회함), NOT_FOUND(장소를 찾지 못함), EXISTING(전시장에 영업시간이 이미 있어 호출하지 않음),
--            UNAVAILABLE(영구 실패라 영업시간 없이 진행)
--   vendor: GOOGLE, MOCK. 호출하지 않은 EXISTING은 비어 있다
--   place_id ~ regular_opening_hours: 구글 응답 원문(google_place_snapshot과 같은 열). mock은 비어 있다
--   opening_hours_text, hours_status: 정규화가 전시장에 반영할 값(place_hours.formatted, status와 같은 뜻)
create table place_hours_snapshot (
    id                    bigint       not null auto_increment,
    external_id           varchar(100) not null,
    attempt_no            int          not null,
    outcome               varchar(20)  not null,
    vendor                varchar(20)  null,
    place_id              varchar(200) null,
    display_name          varchar(300) null,
    formatted_address     varchar(500) null,
    regular_opening_hours json         null,
    opening_hours_text    varchar(500) null,
    hours_status          varchar(20)  null,
    collected_at          datetime(6)  not null,
    primary key (id),
    unique key uk_place_hours_snapshot_external_id (external_id)
) engine=InnoDB;
