package modi.backend.ingestion.event;

/** 도메인 이벤트: 전시가 수집의 마지막 단계를 마쳐 코어에 등록됐다. 수집 모듈이 바깥에 공개한다. */
public record ExhibitionRegistered(String externalId) {
}
