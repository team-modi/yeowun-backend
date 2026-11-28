-- 전시 수집 오케스트레이션(Saga Orchestration) 표. 새 표만 만들고 v1, v2 표는 건드리지 않는다.
--
-- 이 커밋에서는 아직 쓰는 코드가 없다. 코드는 다음 커밋들이 더하고, 그 커밋을 되돌려도 빈 표는 해가 없다.
-- 표 이름은 수집 구조 글과 ingestion-pipeline-lab의 이름을 따르되 external_id 길이는 여운 규칙(varchar(100))에 맞춘다.
-- v1(exhibition_progress, exhibition_outbox, ingestion_run 등), v2(ingestion_* 접두사) 표와 이름이 겹치지 않는다.

-- 전시 하나의 수집. 오케스트레이터가 이 행을 잠가(FOR UPDATE) 같은 전시의 결과 보고를 줄 세운다.
-- 단계 행 넷을 범위로 잠그면 간격까지 잠겨 이웃 전시의 INSERT를 막으므로 잠금 자리를 따로 둔다.
create table exhibition_ingestion (
    external_id varchar(100) not null,
    created_at  datetime(6)  not null,
    primary key (external_id)
) engine=InnoDB;

-- 단계 상태(오케스트레이터만 쓴다). 지금 상태만 둔다.
--   status: PENDING, DISPATCHED, RETRY_WAITING, COMPLETED, HALTED
--   attempt_count: 지시 횟수(시도 상한 판정), attempt_no: 지시마다 1씩 오르는 시도 번호(늦게 온 이전 시도의 보고를 버리는 기준)
--   next_check_at: DISPATCHED면 응답 기한, RETRY_WAITING이면 재시도 시각, PENDING이면 지시 자리를 기다리기 시작한 시각(없으면 의존 대기)
create table ingestion_step (
    external_id   varchar(100) not null,
    step_type     varchar(30)  not null,
    status        varchar(20)  not null,
    attempt_count int          not null default 0,
    attempt_no    int          not null default 0,
    next_check_at datetime(6)  null,
    last_error    varchar(500) null,
    updated_at    datetime(6)  not null,
    primary key (external_id, step_type),
    -- 재지시 주기가 (상태, 시각) 범위로 후보를 고른다.
    key idx_ingestion_step_status_next_check (status, next_check_at),
    -- 동시 지시 상한을 단계 종류마다 센다.
    key idx_ingestion_step_type_status (step_type, status)
) engine=InnoDB;

-- 단계 상태가 언제 왜 바뀌었는지. 상태 표는 완료되면 실패 사유를 지우므로 바뀔 때마다 한 줄씩 남긴다.
create table ingestion_step_history (
    id          bigint       not null auto_increment,
    external_id varchar(100) not null,
    step_type   varchar(30)  not null,
    attempt_no  int          not null,
    from_status varchar(20)  not null,
    to_status   varchar(20)  not null,
    reason      varchar(500) null,
    occurred_at datetime(6)  not null,
    primary key (id),
    key idx_ingestion_step_history_external_id (external_id, id)
) engine=InnoDB;

-- 배달 outbox. 상태 변경과 같은 트랜잭션에 쓰고 릴레이가 Redis Streams로 XADD한다.
-- event_id는 커맨드마다 새로 생기는 메시지 ID이고, 릴레이 재발행과 넘겨받기에서는 그대로다.
create table outbox (
    id           bigint       not null auto_increment,
    event_id     varchar(36)  not null,
    stream       varchar(50)  not null,
    aggregate_id varchar(100) not null,
    payload      text         not null,
    status       varchar(10)  not null,
    created_at   datetime(6)  not null,
    sent_at      datetime(6)  null,
    primary key (id),
    unique key uk_outbox_event_id (event_id),
    key idx_outbox_status_id (status, id)
) engine=InnoDB;

-- 처리 불가 메시지(DLQ 보관). 재처리는 이 행의 상태와 단계 상태를 한 트랜잭션에서 바꾼다.
create table dead_letter (
    id             bigint       not null auto_increment,
    event_id       varchar(36)  not null,
    kind           varchar(20)  not null,
    source_queue   varchar(50)  not null,
    external_id    varchar(100) null,
    step_type      varchar(30)  null,
    reason         varchar(500) not null,
    payload        text         null,
    status         varchar(20)  not null,
    created_at     datetime(6)  not null,
    reprocessed_at datetime(6)  null,
    primary key (id),
    unique key uk_dead_letter_event_id (event_id),
    key idx_dead_letter_status (status, id)
) engine=InnoDB;

-- 하루 한 번의 목록 수집 실행. 두 대가 함께 떠도 날짜 PK를 잠근 한 대만 맡는다.
-- next_check_at은 RUNNING이면 선점이 끝나는 시각, RETRY_WAITING이면 다시 시도할 시각이다.
-- 완료했어도 남길 사유(등록하지 못한 전시 등)는 last_error에 둔다.
create table collect_run (
    run_date      date         not null,
    status        varchar(20)  not null,
    attempt_count int          not null default 0,
    next_check_at datetime(6)  null,
    last_error    varchar(500) null,
    fetched       int          not null default 0,
    created       int          not null default 0,
    started_at    datetime(6)  null,
    finished_at   datetime(6)  null,
    primary key (run_date)
) engine=InnoDB;

-- 워커가 처리한 커맨드 메시지(처리 이력). 사전 체크는 이 행을 조회하고, 사후 체크는 UNIQUE에 걸리면 반영하지 않는다.
create table processed_message (
    id           bigint       not null auto_increment,
    message_id   varchar(36)  not null,
    external_id  varchar(100) not null,
    step_type    varchar(30)  not null,
    attempt_no   int          not null,
    processed_at datetime(6)  not null,
    primary key (id),
    unique key uk_processed_message_message_id (message_id)
) engine=InnoDB;
