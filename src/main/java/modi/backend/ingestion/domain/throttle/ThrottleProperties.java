package modi.backend.ingestion.domain.throttle;

import java.time.Duration;
import java.time.LocalTime;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamName;

/**
 * 외부 API 호출 속도 제한(app.ingestion.throttle). 게이트는 (큐, 그룹)마다 따로 건다.
 *
 * @param mode 게이트를 켜는지. NONE은 게이트 없음(비상 정지), STREAM은 Redis 허가 스트림 게이트
 * @param gates (큐, 그룹)별 정책
 */
@ConfigurationProperties(prefix = "app.ingestion.throttle")
public record ThrottleProperties(Mode mode, List<Gate> gates) {

	public enum Mode {
		/** 게이트 없음. 바로 부르고 429면 OpenAI로 넘긴다. */
		NONE,
		/** Redis 허가 스트림에 발급기가 허가를 올리고 워커가 XREADGROUP BLOCK으로 기다린다. */
		STREAM
	}

	public record Gate(String stream, String group, int ratePerMinute, LocalTime primaryUntil, Duration waitChunk) {
	}

	public ThrottleProperties {
		if (mode == null) {
			mode = Mode.NONE;
		}
		gates = gates == null ? List.of() : List.copyOf(gates);
	}

	public List<GatePolicy> policies() {
		return gates.stream()
				.map(gate -> new GatePolicy(new StreamName(gate.stream()), new StreamGroup(gate.group()),
						gate.ratePerMinute(), gate.primaryUntil(), gate.waitChunk()))
				.toList();
	}
}
