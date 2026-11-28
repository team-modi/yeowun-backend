-- 외부 API 요청 기록(수집 구조 글의 외부 API 처리 이력). 요청하기 전에 한 행을 커밋하고 결과를 받으면 갱신한다.
-- result가 없는 행은 결과를 알 수 없는 요청이고, 다시 실행은 단계의 응답 기한 초과 재지시가 맡는다.
-- 같은 메시지도 넘겨받기 재전달이나 두 워커의 동시 처리로 여러 번 요청될 수 있어 (message_id, api)는 UNIQUE가 아니라 조회 키다.
--
-- 콜 감사(external_api_call_log)와 다른 표다. 콜 감사는 호출 뒤에 붙여 쓰는 비용과 사용량 기록이고(실패해도 삼킨다),
-- 이 표는 호출 전에 커밋해 결과를 모르는 요청을 찾는 기록이다. 랩의 표 이름 external_api_call은 콜 감사 표의 옛 이름
-- (V20에서 만들고 V45에서 external_api_call_log로 바꿈)이라 헷갈리지 않게 external_api_request로 둔다.
create table external_api_request (
    id           bigint       not null auto_increment,
    message_id   varchar(36)  not null,
    api          varchar(30)  not null,
    external_id  varchar(100) not null,
    step_type    varchar(30)  not null,
    attempt_no   int          not null,
    result       varchar(20)  null,
    reason       varchar(500) null,
    requested_at datetime(6)  not null,
    responded_at datetime(6)  null,
    primary key (id),
    key idx_external_api_request_message_api (message_id, api)
) engine=InnoDB;
