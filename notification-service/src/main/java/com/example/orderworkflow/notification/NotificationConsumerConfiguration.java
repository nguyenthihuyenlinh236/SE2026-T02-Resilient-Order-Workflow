package com.example.orderworkflow.notification;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import com.rabbitmq.client.ConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile({"demo", "test"})
@ConditionalOnProperty(name = "notification.consumer.enabled", havingValue = "true")
@EnableConfigurationProperties(NotificationConsumerConfiguration.Settings.class)
class NotificationConsumerConfiguration {
    @ConfigurationProperties("notification.consumer")
    record Settings(@DefaultValue("localhost") String host, @DefaultValue("5672") int port,
                    String password, @DefaultValue("10") int prefetch, Duration retention,
                    int inlineLimit, String keyId, Path keyFile,
                    @DefaultValue List<String> channels) {
    }

    @Bean
    QuarantineCipher quarantineCipher(Settings settings) throws IOException {
        if (settings.keyFile() == null) {
            throw new IllegalArgumentException("An external quarantine key file is required");
        }
        return new QuarantineCipher(settings.keyId(), Base64.getDecoder().decode(
                Files.readString(settings.keyFile()).strip()));
    }

    @Bean
    NotificationQuarantineService notificationQuarantineService(QuarantineRepository repository, QuarantineCipher cipher) {
        return new NotificationQuarantineService(repository, cipher);
    }

    @Bean
    NotificationConsumer notificationConsumer(Settings settings, NotificationDeliveryHandler handler,
                                             NotificationQuarantineService quarantine) {
        if (settings.password() == null || settings.password().isBlank() || settings.prefetch() < 1
                || settings.prefetch() > 65535 || settings.inlineLimit() < 1 || settings.retention() == null
                || settings.retention().isNegative() || settings.retention().isZero()
                || !Set.of("internal", "mock").containsAll(settings.channels())
                || Set.copyOf(settings.channels()).size() != settings.channels().size()) {
            throw new IllegalArgumentException("Explicit demo consumer credentials and policy are required");
        }
        var factory = new ConnectionFactory();
        factory.setHost(settings.host());
        factory.setPort(settings.port());
        factory.setUsername(NotificationDeliveryHandler.CONSUMER_NAME);
        factory.setPassword(settings.password());
        factory.setAutomaticRecoveryEnabled(false);
        return new NotificationConsumer(factory, handler, quarantine, settings.prefetch(),
                settings.inlineLimit(), settings.retention(), settings.channels());
    }
}
