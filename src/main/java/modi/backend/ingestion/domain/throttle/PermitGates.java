package modi.backend.ingestion.domain.throttle;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamName;

/** (큐, 그룹)마다 걸린 허가 게이트. 게이트가 없는 (큐, 그룹)은 지금처럼 바로 읽는다. */
public final class PermitGates {

	private final Map<String, PermitGate> gates;

	private PermitGates(Map<String, PermitGate> gates) {
		this.gates = Map.copyOf(gates);
	}

	public static PermitGates none() {
		return new PermitGates(Map.of());
	}

	public static Builder builder() {
		return new Builder();
	}

	public Optional<PermitGate> of(StreamName stream, StreamGroup group) {
		return Optional.ofNullable(gates.get(key(stream, group)));
	}

	public boolean isEmpty() {
		return gates.isEmpty();
	}

	private static String key(StreamName stream, StreamGroup group) {
		return stream.key() + "|" + group.key();
	}

	public static final class Builder {

		private final Map<String, PermitGate> gates = new HashMap<>();

		public Builder gate(StreamName stream, StreamGroup group, PermitGate gate) {
			if (gates.putIfAbsent(key(stream, group), gate) != null) {
				throw new IllegalStateException("duplicate gate for " + key(stream, group));
			}
			return this;
		}

		public PermitGates build() {
			return new PermitGates(gates);
		}
	}
}
