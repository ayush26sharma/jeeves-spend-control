package dev.spendcontrol;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * Base class for every test on the {@code local} profile. They all share one Spring context and one Postgres
 * container, and each test creates its own teams and cards, so tests never see each other's data.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import({ TestcontainersConfiguration.class, TestData.class })
public abstract class IntegrationTest {

	@Autowired
	protected TestData data;

	@Autowired
	protected MockMvcTester mvc;

	@Autowired
	protected JdbcClient jdbc;

	@DynamicPropertySource
	static void alertsGoToTheTestReceiver(DynamicPropertyRegistry registry) {
		registry.add("spend.alerts.webhook-url", TestAlertReceiver::url);
	}

}
