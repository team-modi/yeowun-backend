package modi.backend.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.ServerSocket;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import modi.backend.ingestion.domain.port.ExhibitionCatalogClient;
import modi.backend.ingestion.interfaces.delivery.IngestionConsumerLoops;

/**
 * 기동 때 Redis가 내려가 있어도 앱은 뜬다(안전 규칙 4, develop과 같은 기동 조건). 수집은 Redis에 기대지만 웹까지 같이 멈추면
 * 비상 정지(INGESTION_AUTO_DELIVERY=false)로 다시 띄워도 서비스가 돌아오지 않는다.
 *
 * <ul>
 *   <li>스위치를 끄면 수집 슬라이스는 기동 때 Redis를 부르지 않는다</li>
 *   <li>스위치를 켜도 컨슈머 그룹을 만들지 못한 채로 루프가 뜨고, Redis가 돌아오면 읽는 쪽이 그룹을 만든다</li>
 * </ul>
 * Redis는 아무도 듣지 않는 포트를 가리키게 해 연결이 바로 거절되게 한다. MySQL만 컨테이너로 띄운다.
 */
@SpringBootTest
@Import(IngestionBootWithoutRedisTest.MySqlOnly.class)
class IngestionBootWithoutRedisTest {

	@MockitoBean
	ExhibitionCatalogClient catalogClient;

	@DynamicPropertySource
	static void redisNobodyListensTo(DynamicPropertyRegistry registry) throws IOException {
		int port;
		try (ServerSocket socket = new ServerSocket(0)) {
			port = socket.getLocalPort();
		}
		registry.add("spring.data.redis.host", () -> "127.0.0.1");
		registry.add("spring.data.redis.port", () -> port);
	}

	@Nested
	@TestPropertySource(properties = "app.ingestion.messaging.auto-delivery=false")
	@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
	class SwitchOff {

		@Autowired
		ApplicationContext context;

		@Autowired
		WebApplicationContext web;

		@Test
		void appStarts_andServesRequests() throws Exception {
			assertThat(context.getBeanNamesForType(IngestionConsumerLoops.class)).isEmpty();
			assertWebIsUp(web);
		}
	}

	@Nested
	@TestPropertySource(properties = "app.ingestion.messaging.auto-delivery=true")
	@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
	class SwitchOn {

		@Autowired
		IngestionConsumerLoops loops;

		@Autowired
		WebApplicationContext web;

		@Test
		void appStarts_withTheLoopsRunning() throws Exception {
			assertThat(loops.isRunning()).isTrue();
			assertWebIsUp(web);
		}
	}

	/** 디스패처까지 요청이 온다(관리자 게이트가 세션 없는 요청을 막는다). */
	private static void assertWebIsUp(WebApplicationContext web) throws Exception {
		MockMvcBuilders.webAppContextSetup(web).build()
				.perform(get("/api-admin/v1/ingestion/summary"))
				.andExpect(status().isUnauthorized());
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class MySqlOnly {

		@Bean
		@ServiceConnection
		MySQLContainer mysqlContainer() {
			return new MySQLContainer(DockerImageName.parse("mysql:latest"))
					.withCommand("--max-connections=1000", "--default-time-zone=+09:00");
		}
	}
}
