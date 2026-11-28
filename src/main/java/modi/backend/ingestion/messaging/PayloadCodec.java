package modi.backend.ingestion.messaging;

import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 메시지 payload(문자열 필드 맵)와 JSON 사이 변환. 필드는 모두 문자열이라 형 정보가 필요 없다. */
@Component
public class PayloadCodec {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final TypeReference<Map<String, String>> FIELDS = new TypeReference<>() {
	};

	public String encode(Map<String, String> fields) {
		return JSON.writeValueAsString(fields);
	}

	public Map<String, String> decode(String payload) {
		return JSON.readValue(payload, FIELDS);
	}
}
