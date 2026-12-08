package com.example.orderworkflow.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory.ConfirmType;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

class OutboxPublisherConfigurationTests {
    @Test
    void refusesAdminCredentialsMissingCorrelatedConfirmsOrReturns() {
        for (String invalid : new String[] {"admin", "confirms", "returns", "mandatory"}) {
            context(invalid).run(app -> assertThat(app.getStartupFailure())
                    .hasRootCauseMessage("Outbox requires dedicated publisher credentials, correlated confirms and returns"));
        }
    }

    @Test
    void refusesNonPositiveRetryIntervals() {
        context("none").withPropertyValues("order.outbox.publisher.backoff=1s,0s")
                .run(app -> assertThat(app.getStartupFailure()).hasRootCauseMessage("backoff must contain positive intervals"));
        context("none").withPropertyValues("order.outbox.publisher.background-interval=-1s")
                .run(app -> assertThat(app.getStartupFailure())
                        .hasRootCauseMessage("backgroundInterval must be at least one millisecond"));
    }

    private ApplicationContextRunner context(String invalid) {
        return new ApplicationContextRunner()
                .withUserConfiguration(OutboxPublisherConfiguration.class)
                .withPropertyValues("order.outbox.publisher.enabled=true")
                .withBean(OutboxPublisherRepository.class, () -> mock(OutboxPublisherRepository.class))
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(RabbitProperties.class, () -> {
                    RabbitProperties properties = new RabbitProperties();
                    properties.setUsername(invalid.equals("admin") ? "workflow-admin" : "order-outbox-publisher");
                    properties.setPassword("test-fixture");
                    properties.setPublisherConfirmType(invalid.equals("confirms")
                            ? ConfirmType.SIMPLE : ConfirmType.CORRELATED);
                    properties.setPublisherReturns(!invalid.equals("returns"));
                    properties.getTemplate().setMandatory(!invalid.equals("mandatory"));
                    return properties;
                });
    }
}
