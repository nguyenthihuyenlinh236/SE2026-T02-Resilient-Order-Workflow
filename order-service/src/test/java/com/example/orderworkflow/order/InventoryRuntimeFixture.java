package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.*;

import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ItemRequest;
import com.example.orderworkflow.order.orchestration.ForwardHttpClient;
import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator;
import com.example.orderworkflow.order.repository.*;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.DataOutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@DirtiesContext
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"spring.flyway.enabled=true","spring.sql.init.mode=never","server.address=127.0.0.1",
                "management.health.rabbit.enabled=false"})
abstract class InventoryRuntimeFixture {
    private static String secret() { return UUID.randomUUID().toString() + UUID.randomUUID(); }
    @Container static final PostgreSQLContainer<?> ORDER = new PostgreSQLContainer<>("postgres:16-alpine")
            .withPassword(secret());
    static final String INVENTORY = secret();
    static final String ORDER_TOKEN = secret();
    static final String PASSWORD = secret();
    static Path store;
    static Path trust;
    static URI origin;
    static SSLContext tls;
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired OrderService orders;
    @Autowired SagaRepository sagas;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired ForwardProgress progress;
    @Autowired OrderStateMachine machine;
    @Autowired DurableRetryRepository retry;
    @Autowired OwnerJournalProofProperties settings;
    private PostgreSQLContainer<?> stock;
    private Process process;
    JdbcTemplate inventory;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) throws Exception {
        try (var socket = new ServerSocket(0)) {
            origin = URI.create("https://127.0.0.1:" + socket.getLocalPort());
        }
        var dir = Files.createTempDirectory("inventory-runtime");
        store = dir.resolve("server.p12");
        trust = dir.resolve("trust.p12");
        for (var path : List.of(dir,store,trust)) path.toFile().deleteOnExit();
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","keytool").toString(),
                "-genkeypair","-alias","localhost","-keyalg","RSA","-dname","CN=localhost",
                "-ext","SAN=dns:localhost,ip:127.0.0.1","-keystore",store.toString(),"-storetype","PKCS12",
                "-storepass",PASSWORD,"-validity","2","-noprompt").start();
        try {
            assertTrue(keytool.waitFor(15,TimeUnit.SECONDS));
            assertEquals(0,keytool.exitValue());
        } finally {
            keytool.destroyForcibly();
        }
        var ca = KeyStore.getInstance("PKCS12");
        ca.load(null,null);
        ca.setCertificateEntry("forward-fixture",
                KeyStore.getInstance(store.toFile(),PASSWORD.toCharArray()).getCertificate("localhost"));
        try (var out = Files.newOutputStream(trust)) { ca.store(out,PASSWORD.toCharArray()); }
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(ca);
        tls = SSLContext.getInstance("TLS");
        tls.init(null,tm.getTrustManagers(),null);
        p.add("spring.datasource.url",ORDER::getJdbcUrl);
        p.add("spring.datasource.username",ORDER::getUsername);
        p.add("spring.datasource.password",ORDER::getPassword);
        p.add("ORDER_INTERNAL_INVENTORY_TOKEN",() -> ORDER_TOKEN);
        p.add("server.ssl.enabled",() -> true);
        p.add("server.ssl.key-store",store::toUri);
        p.add("server.ssl.key-store-password",() -> PASSWORD);
        p.add("server.ssl.key-store-type",() -> "PKCS12");
        p.add("order.evidence.proof.inventory.base-url",() -> origin.toString());
        p.add("order.evidence.proof.inventory.bearer-token",() -> INVENTORY);
        p.add("order.evidence.proof.ssl-bundle",() -> "evidence");
        p.add("spring.ssl.bundle.jks.evidence.truststore.location",trust::toUri);
        p.add("spring.ssl.bundle.jks.evidence.truststore.password",() -> PASSWORD);
        p.add("spring.ssl.bundle.jks.evidence.truststore.type",() -> "PKCS12");
    }

    @BeforeEach
    void startInventory(@TempDir(cleanup=org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path temp) throws Exception {
        stock = new PostgreSQLContainer<>("postgres:16-alpine").withPassword(secret());
        var cfg = new HashMap<String,String>();
        RealForwardWorkflowIntegrationTests.provision(stock,"inventory",cfg);
        var loader = Files.createDirectory(temp.resolve("loader"));
        var resource = AutonomousForwardFixture.class.getName().replace('.','/') + ".class";
        Files.createDirectories(loader.resolve(resource).getParent());
        try (var input = AutonomousForwardFixture.class.getResourceAsStream("/" + resource)) {
            Files.copy(input,loader.resolve(resource));
        }
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-XX:TieredStopAtLevel=1","-Djavax.net.ssl.trustStore=" + trust,
                "-Djavax.net.ssl.trustStorePassword=" + PASSWORD,"-Dloader.path=" + loader,
                "-Dloader.main=" + AutonomousForwardFixture.class.getName(),"-cp",
                Path.of(System.getProperty("test.inventory.runtime.jar")).toRealPath().toString(),
                "org.springframework.boot.loader.launch.PropertiesLauncher");
        var env = builder.environment();
        env.clear();
        env.put("SPRING_PROFILES_ACTIVE","inventory-evidence-autonomous-it");
        env.put("FIXTURE_SERVICE","inventory");
        env.put("FIXTURE_DATABASE",cfg.get("INVENTORY_DATABASE"));
        env.put("SPRING_DATASOURCE_URL",cfg.get("INVENTORY_URL"));
        env.put("SPRING_DATASOURCE_USERNAME",cfg.get("INVENTORY_LOGIN"));
        env.put("SPRING_DATASOURCE_PASSWORD",cfg.get("INVENTORY_PASSWORD"));
        env.put("SPRING_FLYWAY_ENABLED","false");
        env.put("SPRING_SQL_INIT_MODE","never");
        env.put("SERVER_ADDRESS","127.0.0.1");
        env.put("SERVER_PORT",String.valueOf(origin.getPort()));
        env.put("SERVER_SSL_ENABLED","true");
        env.put("SERVER_SSL_KEYSTORE",store.toUri().toString());
        env.put("SERVER_SSL_KEYSTOREPASSWORD",PASSWORD);
        env.put("SERVER_SSL_KEYSTORETYPE","PKCS12");
        env.put("MANAGEMENT_HEALTH_RABBIT_ENABLED","false");
        env.put("INVENTORY_INTERNAL_ORDER_TOKEN",INVENTORY);
        env.put("ORDER_INTERNAL_INVENTORY_TOKEN",ORDER_TOKEN);
        env.put("INVENTORY_ORDER_GATE_ORIGIN","https://127.0.0.1:" + port);
        env.put("INVENTORY_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED","true");
        env.put("INVENTORY_EVIDENCE_DELIVERY_FIXTURE_SENDER_ENABLED","true");
        env.put("INVENTORY_EVIDENCE_DELIVERY_AUTONOMOUS_ENABLED","true");
        env.put("INVENTORY_EVIDENCE_DELIVERY_ORDER_ORIGIN","https://127.0.0.1:" + port);
        env.put("INVENTORY_EVIDENCE_DELIVERY_SSL_BUNDLE","evidence");
        env.put("SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_LOCATION",trust.toUri().toString());
        env.put("SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_PASSWORD",PASSWORD);
        env.put("SPRING_SSL_BUNDLE_JKS_EVIDENCE_TRUSTSTORE_TYPE","PKCS12");
        configure(env);
        process = builder.directory(temp.toFile()).redirectErrorStream(true)
                .redirectOutput(temp.resolve("inventory.log").toFile()).start();
        var manifest = new DataOutputStream(process.getOutputStream());
        manifest.writeUTF(cfg.get("INVENTORY_PIN"));
        manifest.flush();
        var client = HttpClient.newBuilder().sslContext(tls).build();
        assertEquals(200,client.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(3)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
        var probe = HttpRequest.newBuilder(origin.resolve("/actuator/health")).timeout(Duration.ofSeconds(2)).GET().build();
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (true) {
            assertTrue(process.isAlive() && System.nanoTime() < deadline, "Inventory startup failed at " + temp);
            if (Files.exists(temp.resolve("datasource-verified"))
                    && client.send(probe,HttpResponse.BodyHandlers.discarding()).statusCode()==200) break;
            Thread.sleep(100);
        }
        var ds = new DriverManagerDataSource(cfg.get("INVENTORY_URL"),cfg.get("INVENTORY_LOGIN"),cfg.get("INVENTORY_PASSWORD"));
        AutonomousForwardFixture.verify(ds,cfg.get("INVENTORY_PIN"));
        inventory = new JdbcTemplate(ds);
    }

    abstract void configure(Map<String,String> env);

    @AfterEach
    void stopInventory() throws Exception {
        try {
            if (process != null) {
                process.getOutputStream().close();
                if (!process.waitFor(12,TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(5,TimeUnit.SECONDS));
                }
            }
        } finally {
            if (stock != null) stock.close();
        }
    }

    SagaRepository.ForwardClaim create() {
        String id = UUID.randomUUID().toString();
        inventory.update("""
                INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                VALUES (?, 'SKU-1', ?, 'Fixture', 10)
                """,UUID.randomUUID(),id);
        jdbc.update("INSERT INTO users(principal_id,username,password_hash,roles,status) VALUES (?,?,?,ARRAY['CUSTOMER'],'ACTIVE')",
                id,id,"fixture-only");
        jdbc.update("INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active) VALUES (?,'SKU-1','Fixture',100,'VND',true)",id);
        var principal = org.mockito.Mockito.mock(OrderPrincipal.class);
        org.mockito.Mockito.when(principal.principalId()).thenReturn(id);
        org.mockito.Mockito.when(principal.roles()).thenReturn(List.of("CUSTOMER"));
        var result = orders.create(new CreateOrderRequest(id,List.of(new ItemRequest("SKU-1",2)),
                "MOCK_BALANCE",true),principal,id,"trace");
        assertEquals(202,result.status());
        var handle = sagas.claimNextForward(Duration.ofSeconds(30)).orElseThrow();
        assertEquals(result.body().required("orderId").asText(),handle.orderId());
        return handle;
    }

    ForwardRunner reserveRunner(URI target) {
        var client = new ForwardHttpClient(target,INVENTORY,Duration.ofSeconds(5),tls,json);
        return new ForwardRunner(sagas,new ForwardSagaOrchestrator(sagas,persistence,client,null),progress);
    }
}
