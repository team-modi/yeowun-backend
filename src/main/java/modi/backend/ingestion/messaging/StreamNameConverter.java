package modi.backend.ingestion.messaging;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** outbox.stream 컬럼에는 스트림 키 문자열을 그대로 둔다. */
@Converter
public class StreamNameConverter implements AttributeConverter<StreamName, String> {

	@Override
	public String convertToDatabaseColumn(StreamName stream) {
		return stream == null ? null : stream.key();
	}

	@Override
	public StreamName convertToEntityAttribute(String key) {
		return key == null ? null : new StreamName(key);
	}
}
