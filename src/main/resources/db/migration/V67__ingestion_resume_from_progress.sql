-- v1이 처리 중이던 전시를 새 수집 경로가 이어받게 수집 행을 만든다. v1 표는 읽기만 하고 고치지 않는다.
--
-- 왜: 새 경로는 목록 스냅샷(culture_list_snapshot)에 이미 있는 전시를 "이미 본 전시"로 보고 다시 시작하지 않는다.
--   v1이 목록에서 스테이징했지만 아직 등록하지 못한 전시(exhibition_progress PENDING, ENRICHING)는 그대로 두면
--   어느 경로도 처리하지 않는 고아가 된다. 그 전시마다 수집 행 하나와 단계 행 넷을 만들어 상세부터 다시 시작한다.
--
-- 대상: exhibition_progress.status가 PENDING 또는 ENRICHING이고, exhibitions에 같은 external_id가 없고,
--   목록 스냅샷이 있는 전시(v1은 목록 원장과 진행 행을 같은 트랜잭션에 쓰므로 정상이면 늘 있다.
--   새 경로의 정규화도 목록 스냅샷을 읽는다. external_id 길이도 이 조인이 varchar(100) 안으로 묶는다).
--   COMPLETED는 이미 등록됐고, FAILED는 v1이 영구 실패로 본 것이라 이어받지 않는다(다시 불러도 비용만 든다).
--
-- 단계 행: 상세(DETAIL_COLLECTION)는 PENDING에 next_check_at = now라 재지시 주기가 "지시 자리를 기다리는 단계"로 집어
--   바로 지시한다. 장르, 영업시간, 정규화는 PENDING에 next_check_at 없음(의존 대기)이다. 시도 횟수와 번호는 0에서 시작하고,
--   v1이 써 둔 상세, 장르 원장은 attempt_no 0이라 새 시도(1)가 덮는다.
--
-- 멱등: 수집 행이 이미 있는 전시는 단계 행도 만들지 않고(첫 문장의 not exists), 두 문장 모두 INSERT IGNORE라
--   같은 키는 건너뛴다. 넣는 값은 상수와 varchar(100) 열뿐이라 IGNORE가 삼킬 길이 초과나 NULL 오류가 없다.
-- 두 문장의 대상 조건은 같아야 한다. 단계 행을 먼저 넣는 이유는 첫 문장이 "수집 행 없음"으로 새 전시를 가려내기 때문이다.

insert ignore into ingestion_step
    (external_id, step_type, status, attempt_count, attempt_no, next_check_at, last_error, updated_at)
select p.external_id,
       s.step_type,
       'PENDING',
       0,
       0,
       case when s.step_type = 'DETAIL_COLLECTION' then now(6) end,
       null,
       now(6)
  from exhibition_progress p
  join culture_list_snapshot l on l.external_id = p.external_id
  cross join (select 'DETAIL_COLLECTION' as step_type
              union all select 'GENRE_CLASSIFICATION'
              union all select 'HOURS_COLLECTION'
              union all select 'NORMALIZATION') s
 where p.status in ('PENDING', 'ENRICHING')
   and not exists (select 1 from exhibitions e where e.external_id = p.external_id)
   and not exists (select 1 from exhibition_ingestion i where i.external_id = p.external_id);

insert ignore into exhibition_ingestion (external_id, created_at)
select p.external_id, now(6)
  from exhibition_progress p
  join culture_list_snapshot l on l.external_id = p.external_id
 where p.status in ('PENDING', 'ENRICHING')
   and not exists (select 1 from exhibitions e where e.external_id = p.external_id);
