package modi.backend.ingestion.domain.throttle;

/**
 * 허가 게이트가 정한 이번 실행의 차선.
 *
 * <ul>
 *   <li>PRIMARY: 허가를 받았다. 주 공급자(장르는 무료 Gemini)를 부른다</li>
 *   <li>OVERFLOW: 마감이 지나 기다리지 않기로 했고 허가도 없다. 대체 공급자(장르는 유료 OpenAI)를 바로 부른다</li>
 * </ul>
 * 게이트가 없는 큐의 실행은 언제나 PRIMARY다.
 */
public enum Lane {
	PRIMARY,
	OVERFLOW
}
