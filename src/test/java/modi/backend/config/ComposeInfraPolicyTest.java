package modi.backend.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 운영 compose의 인프라 정책(자동 재시작, 데이터 저장소 포트 노출 범위)을 고정한다.
 *
 * <ul>
 *   <li>재시작 정책이 없으면 컨테이너가 죽거나 EC2가 재부팅됐을 때 다음 배포 전까지 다시 뜨지 않는다.
 *       nginx만 살아 있고 뒤의 앱, DB, Redis가 비어 수집과 서비스가 함께 멈춘다</li>
 *   <li>레포가 공개라 compose의 DB 비밀번호가 드러나 있고 Redis는 비밀번호가 없다. 보안 그룹 하나에만 기대지 않도록
 *       MySQL과 Redis는 호스트 루프백에만 연다(같은 compose 네트워크의 앱은 서비스 이름으로 붙고,
 *       호스트에서는 SSH 터널로 127.0.0.1에 붙는다)</li>
 * </ul>
 */
class ComposeInfraPolicyTest {

	/** 죽으면 서비스나 수집이 멈추는 컨테이너. */
	private static final List<String> MUST_RESTART = List.of("mysql", "mysql-replica", "redis", "app-1", "app-2");

	/** 밖으로 열리면 안 되는 데이터 저장소. */
	private static final List<String> LOOPBACK_ONLY = List.of("mysql", "redis");

	@Test
	@DisplayName("앱, DB, Redis 컨테이너는 죽거나 서버가 재부팅되면 스스로 다시 뜬다")
	void core_services_restart_unless_stopped() {
		for (String name : MUST_RESTART) {
			assertThat(service(name).get("restart"))
					.as("compose.yaml %s 서비스에 restart: unless-stopped가 없으면 죽은 뒤 다음 배포까지 비어 있다", name)
					.isEqualTo("unless-stopped");
		}
	}

	@Test
	@DisplayName("MySQL과 Redis의 호스트 포트는 루프백에만 열린다")
	@SuppressWarnings("unchecked")
	void data_stores_publish_only_on_loopback() {
		for (String name : LOOPBACK_ONLY) {
			List<String> ports = (List<String>) service(name).getOrDefault("ports", List.of());
			assertThat(ports)
					.as("compose.yaml %s 포트가 0.0.0.0에 열리면 보안 그룹 하나만 남는다", name)
					.allSatisfy(port -> assertThat(port).startsWith("127.0.0.1:"));
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> service(String name) {
		Path compose = Path.of("compose.yaml");
		assertThat(compose).as("프로젝트 루트에서 compose.yaml을 찾지 못했다").exists();
		try {
			Map<String, Object> root = new Yaml().load(Files.readString(compose));
			Map<String, Object> services = (Map<String, Object>) root.get("services");
			Map<String, Object> service = (Map<String, Object>) services.get(name);
			assertThat(service).as("compose.yaml에 %s 서비스가 없다", name).isNotNull();
			return service;
		} catch (java.io.IOException e) {
			throw new IllegalStateException("compose.yaml을 읽지 못했다", e);
		}
	}
}
