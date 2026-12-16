package com.example.orderworkflow.inventory;

import com.example.orderworkflow.inventory.service.InventoryEvidenceSender;
import com.example.orderworkflow.inventory.service.InventoryEvidenceDeliveryResume;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

// Infrastructure-independent HTTP smoke test. Live readiness checks must also
// exercise PostgreSQL and RabbitMQ with their health contributors enabled.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.health.db.enabled=false", "management.health.rabbit.enabled=false",
                "spring.flyway.enabled=false"})
class InventoryServiceApplicationTests {

    @Autowired
    private TestRestTemplate restTemplate;
    @Autowired
    private ApplicationContext context;

    @Test
    void evidenceSenderIsDisabledByDefault() {
        assertThat(context.getBeansOfType(InventoryEvidenceSender.class)).isEmpty();
        assertThat(context.getBeansOfType(InventoryEvidenceDeliveryResume.class)).isEmpty();
    }

    @Test
    void healthEndpointReportsUp() {
        var response = restTemplate.getForEntity("/actuator/health", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("status", "UP");
    }
}
