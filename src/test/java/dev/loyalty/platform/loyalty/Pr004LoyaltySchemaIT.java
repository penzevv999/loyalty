package dev.loyalty.platform.loyalty;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import dev.loyalty.platform.httpguard.LoyaltyBoundaryFixtures.IndirectPurchaseController;
import dev.loyalty.platform.httpguard.LoyaltyBoundaryFixtures.IndirectRedemptionController;
import dev.loyalty.platform.httpguard.LoyaltyBoundaryFixtures.PortAdapter;
import dev.loyalty.platform.httpguard.LoyaltyBoundaryFixtures.PortController;
import dev.loyalty.platform.httpguard.LoyaltyBoundaryFixtures.PurchasePort;
import dev.loyalty.platform.identity.web.StaffController;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import dev.loyalty.platform.loyalty.api.PointsPurchaseCommand;
import dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor;
import dev.loyalty.platform.loyalty.stamps.RewardRedemptionExecutor;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.postgresql.util.PSQLException;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.util.ClassUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class Pr004LoyaltySchemaIT {

    private static final String V1_SHA1 = "abcb135eb6053cceeaf5c48e03e473162d6c0b4e";
    private static final String V2_SHA1 = "82646a2af67e17ff32b69f8b0f6dcf35061506fb";
    private static final String V3_SHA1 = "fa42648bbce02fd61d981f760e48bdc3ef9911f7";
    private static final String PASSWORD_HASH = "$2a$12$aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Flyway flyway;

    @Autowired
    OutboxWriter outbox;

    @Autowired
    ObjectMapper json;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    Environment environment;

    @Autowired
    ApplicationContext applicationContext;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Test
    void ldb01To08FlywayObjectsAndNoLoyaltyApi() throws Exception {
        assertThat(jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
        assertThat(jdbc.queryForObject(
                "select count(*) from flyway_schema_history where not success", Integer.class)).isZero();
        int history = jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class);
        flyway.migrate();
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class)).isEqualTo(history);

        assertThat(jdbc.queryForList("""
                select table_name from information_schema.tables
                where table_schema = 'loyalty' and table_type = 'BASE TABLE'
                order by 1
                """, String.class)).containsExactly(
                "account", "ledger_entry", "manual_purchase_policy", "operation", "points_lot",
                "program_version", "purchase_authorization", "reward", "stamp_cycle");
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.tables
                where table_schema = 'infrastructure' and table_type = 'BASE TABLE'
                """, Integer.class)).isEqualTo(2);

        byte[] runtime = Files.readAllBytes(Path.of("src/main/resources/db/migration/V4__loyalty_engine.sql"));
        byte[] candidate = Files.readAllBytes(Path.of("spec/db/migration-candidate/V4__loyalty_engine.sql"));
        assertThat(runtime).isEqualTo(candidate);
        assertThat(new String(runtime)).doesNotContain("CREATE TABLE infrastructure.outbox_event");
        assertThat(Files.list(Path.of("src/main/resources/db/migration")).map(path -> path.getFileName().toString()).toList())
                .containsExactlyInAnyOrder(
                        "V1__bootstrap.sql",
                        "V2__identity_organizations_customers.sql",
                        "V3__infrastructure_outbox.sql",
                        "V4__loyalty_engine.sql",
                        "V5__identity_membership_security.sql",
                        "V6__customer_registration_session.sql",
                        "V7__customer_qr_presentation.sql",
                        "V8__staff_browser_session.sql",
                        "V9__manual_purchase_authorization.sql",
                        "V10__purchase_authorization_binding.sql");
        assertThat(sha1(Path.of("src/main/resources/db/migration/V1__bootstrap.sql"))).isEqualTo(V1_SHA1);
        assertThat(sha1(Path.of("src/main/resources/db/migration/V2__identity_organizations_customers.sql"))).isEqualTo(V2_SHA1);
        assertThat(sha1(Path.of("src/main/resources/db/migration/V3__infrastructure_outbox.sql"))).isEqualTo(V3_SHA1);

        assertThat(jdbc.queryForList("""
                select column_name from information_schema.columns
                where table_schema = 'infrastructure' and table_name = 'outbox_event'
                order by ordinal_position
                """, String.class)).containsExactly(
                "id", "organization_id", "producer", "aggregate_type", "aggregate_id", "event_type",
                "schema_version", "payload", "correlation_id", "created_at", "published_at",
                "next_attempt_at", "attempt_count", "lease_owner", "lease_token", "lease_until",
                "dead_at", "last_error_code");
        assertThat(jdbc.queryForList("""
                select indexname from pg_indexes
                where schemaname = 'infrastructure' and tablename = 'outbox_event'
                order by 1
                """, String.class)).containsExactly(
                "idx_outbox_lease_until", "idx_outbox_org_created", "idx_outbox_ready", "outbox_event_pkey");
        assertThat(jdbc.queryForObject("""
                select count(*) from pg_trigger
                where tgrelid = 'infrastructure.outbox_event'::regclass and not tgisinternal
                  and tgname = 'trg_outbox_guard_envelope'
                """, Integer.class)).isEqualTo(1);

        assertThat(jdbc.queryForList("""
                select indexname from pg_indexes
                where schemaname = 'loyalty'
                order by 1
                """, String.class)).contains(
                "idx_loyalty_ledger_account_time",
                "idx_loyalty_ledger_causality",
                "idx_loyalty_ledger_lot",
                "idx_loyalty_ledger_operation",
                "idx_loyalty_operation_member_time",
                "idx_points_lot_fefo",
                "uq_loyalty_operation_idempotency",
                "uq_loyalty_single_completed_cancellation");
        assertThat(jdbc.queryForList("""
                select conname from pg_constraint
                where conname in (
                    'fk_loyalty_program_organization',
                    'fk_loyalty_account_membership',
                    'fk_loyalty_operation_membership',
                    'fk_loyalty_operation_location',
                    'fk_loyalty_operation_actor')
                order by 1
                """, String.class)).containsExactly(
                "fk_loyalty_account_membership",
                "fk_loyalty_operation_actor",
                "fk_loyalty_operation_location",
                "fk_loyalty_operation_membership",
                "fk_loyalty_program_organization");
        assertThat(jdbc.queryForList("""
                select tgname from pg_trigger
                where tgrelid::regclass::text like 'loyalty.%' and not tgisinternal
                order by 1
                """, String.class)).containsExactly(
                "trg_apply_ledger_entry",
                "trg_ledger_immutable",
                "trg_operation_guard",
                "trg_points_lot_identity",
                "trg_program_version_immutable",
                "trg_reward_identity",
                "trg_stamp_cycle_identity");
        assertThat(jdbc.queryForList("""
                select p.proname from pg_proc p
                join pg_namespace n on n.oid = p.pronamespace
                where n.nspname = 'loyalty'
                order by 1
                """, String.class)).containsExactly(
                "fn_apply_ledger_entry",
                "fn_immutable_history",
                "fn_operation_guard",
                "fn_projection_identity_guard");

        assertThat(mappings.getHandlerMethods().keySet().stream().map(Object::toString).map(String::toLowerCase))
                .noneMatch(path -> path.contains("/loyalty"));
        mappings.getHandlerMethods().forEach((info, handler) -> {
            assertThat(loyaltyExposure(handler.getBeanType())).as(info + " " + handler).isEmpty();
            assertRegisteredHop(info + " " + handler, handler.getBeanType());
            assertThat(methodExposure(handler.getMethod())).as(handler.toString()).isEmpty();
        });
        applicationContext.getBeansWithAnnotation(Controller.class).forEach((name, bean) -> {
            Class<?> type = ClassUtils.getUserClass(bean);
            assertThat(loyaltyExposure(type)).as(name).isEmpty();
            assertRegisteredHop(name, type);
        });
        applicationContext.getBeansWithAnnotation(ControllerAdvice.class).forEach((name, bean) -> {
            Class<?> type = ClassUtils.getUserClass(bean);
            assertThat(loyaltyExposure(type)).as(name).isEmpty();
            assertThat(oneHopExposure(type)).as(name).isEmpty();
        });
        applicationContext.getBeansOfType(RouterFunction.class).forEach((name, route) -> {
            assertThat(loyaltyExposure(route.getClass()))
                    .as(name + " registered class only; lambda bodies are not traversed")
                    .isEmpty();
            assertThat(oneHopExposure(route.getClass()))
                    .as(name + " one concrete hop; lambda captures are outside this guard")
                    .isEmpty();
        });
        assertThat(environment.getProperty("app.outbox.dispatch.enabled", Boolean.class)).isFalse();
    }

    @Test
    void loyaltyHttpBoundaryDetectsAPurchaseHandlerWithoutALoyaltyUrl() throws Exception {
        assertThat(loyaltyExposure(SyntheticPurchaseController.class))
                .contains("dev.loyalty.platform.loyalty.points.PointsPurchaseExecutor");
        Method purchase = SyntheticPurchaseController.class.getDeclaredMethod("purchase", PointsPurchaseCommand.class);
        assertThat(methodExposure(purchase))
                .contains("dev.loyalty.platform.loyalty.api.PointsPurchaseCommand");
        assertThat(loyaltyExposure(StaffController.class)).isEmpty();
        assertThat(loyaltyExposure(PointsPurchaseExecutor.class))
                .contains(PointsPurchaseExecutor.class.getName());
    }

    @Test
    void oneHopServiceInjectionIsRejectedAndHarmlessControllersStayClean() {
        assertThat(loyaltyExposure(IndirectPurchaseController.class)).isEmpty();
        assertThat(oneHopExposure(IndirectPurchaseController.class, type -> type))
                .contains(PointsPurchaseExecutor.class.getName());
        assertThat(loyaltyExposure(IndirectRedemptionController.class)).isEmpty();
        assertThat(oneHopExposure(IndirectRedemptionController.class, type -> type))
                .contains(RewardRedemptionExecutor.class.getName());
        assertThat(loyaltyExposure(PortController.class)).isEmpty();
        assertThat(oneHopExposure(PortController.class,
                type -> type == PurchasePort.class ? PortAdapter.class : null))
                .contains(PointsPurchaseExecutor.class.getName());
        assertThat(oneHopExposure(PortController.class, type -> null)).isEmpty();
        assertThat(oneHopExposure(StaffController.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(IndirectPurchaseController.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(IndirectRedemptionController.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(PortController.class)).isEmpty();
        System.out.println("WP2 routerFunctions="
                + applicationContext.getBeansOfType(RouterFunction.class).size()
                + " handlers=" + mappings.getHandlerMethods().size()
                + " guard=direct-plus-one-hop lambda-bodies-not-analyzed");
    }

    @Test
    void uniqueJdkProxyTargetIsVisibleToTheRegisteredHandlerGuard() {
        DefaultListableBeanFactory factory = (DefaultListableBeanFactory) applicationContext.getAutowireCapableBeanFactory();
        assertThat(applicationContext.getBeanNamesForType(PurchasePort.class)).isEmpty();

        factory.registerSingleton("d2f01ConcretePurchasePort", new PortAdapter(null));
        try {
            Class<?> published = applicationContext.getType("d2f01ConcretePurchasePort");
            assertThat(Proxy.isProxyClass(published)).isFalse();
            assertThat(published).isEqualTo(PortAdapter.class);
            List<String> hits = oneHopExposure(PortController.class);
            assertThat(hits).contains(PointsPurchaseExecutor.class.getName());
            System.out.println("D2F01_CONCRETE beanType=" + published.getName()
                    + " scanned=" + published.getName()
                    + " hits=" + hits);
        } finally {
            factory.destroySingleton("d2f01ConcretePurchasePort");
        }

        PurchasePort proxy = jdkPurchasePort();
        factory.registerSingleton("d2f01ProxyPurchasePort", proxy);
        try {
            Class<?> published = applicationContext.getType("d2f01ProxyPurchasePort");
            Object bean = applicationContext.getBean("d2f01ProxyPurchasePort");
            assertThat(applicationContext.getBeanNamesForType(PurchasePort.class))
                    .containsExactly("d2f01ProxyPurchasePort");
            assertThat(Proxy.isProxyClass(published)).isTrue();
            assertThat(AopUtils.isJdkDynamicProxy(bean)).isTrue();
            assertThat(published).isNotEqualTo(PortAdapter.class);
            assertThat(ClassUtils.getUserClass(published)).isEqualTo(published);
            assertThat(AopUtils.getTargetClass(bean)).isEqualTo(PortAdapter.class);
            List<String> hits = oneHopExposure(PortController.class);
            assertThat(hits).contains(PointsPurchaseExecutor.class.getName());
            System.out.println("D2F01_JDK_PROXY beanType=" + published.getName()
                    + " userClass=" + ClassUtils.getUserClass(published).getName()
                    + " target=" + AopUtils.getTargetClass(bean).getName()
                    + " hits=" + hits);
        } finally {
            factory.destroySingleton("d2f01ProxyPurchasePort");
        }

        factory.registerSingleton("d2f01AmbiguousLeft", new PortAdapter(null));
        factory.registerSingleton("d2f01AmbiguousRight", new PortAdapter(null));
        try {
            List<String> hits = oneHopExposure(PortController.class);
            assertThat(hits).contains("ambiguous-spring-target:" + PurchasePort.class.getName());
            assertThat(hits).doesNotContain(PointsPurchaseExecutor.class.getName());
            System.out.println("D2F01_AMBIGUOUS hits=" + hits);
        } finally {
            factory.destroySingleton("d2f01AmbiguousLeft");
            factory.destroySingleton("d2f01AmbiguousRight");
        }

        mappings.getHandlerMethods().forEach((info, handler) -> {
            assertThat(loyaltyExposure(handler.getBeanType())).as(info.toString()).isEmpty();
            assertRegisteredHop(info.toString(), handler.getBeanType());
        });
        assertThat(oneHopExposure(StaffController.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(RouterFunction.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(PortController.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(PortAdapter.class)).isEmpty();
        assertThat(applicationContext.getBeanNamesForType(PurchasePort.class)).isEmpty();
    }

    private static PurchasePort jdkPurchasePort() {
        ProxyFactory factory = new ProxyFactory(new PortAdapter(null));
        factory.setProxyTargetClass(false);
        return (PurchasePort) factory.getProxy();
    }

    @Test
    void ldb09To17TenantForeignKeysRejectCrossOrganizationReferences() {
        Shop left = shop();
        Shop right = shop();
        assertThat(left.org).isNotEqualTo(right.org);
        assertThat(jdbc.queryForObject("select inn from organizations.organization where id = ?", String.class, left.org))
                .isEqualTo(jdbc.queryForObject("select inn from organizations.organization where id = ?", String.class, right.org));

        UUID program = program(left.org, 1);
        assertThat(count("loyalty.program_version", program)).isEqualTo(1);
        UUID missingOrg = UUID.randomUUID();
        assertViolation(() -> program(missingOrg, 1), "23503", "fk_loyalty_program_organization");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.program_version where organization_id = ?",
                Integer.class, missingOrg)).isZero();

        UUID account = account(left, "POINTS");
        assertThat(count("loyalty.account", account)).isEqualTo(1);
        assertViolation(() -> account(left.org, UUID.randomUUID(), "POINTS"), "23503", "fk_loyalty_account_membership");
        assertViolation(() -> account(left.org, right.membership, "POINTS"), "23503", "fk_loyalty_account_membership");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.account where organization_id = ? and membership_id = ?",
                Integer.class, left.org, right.membership)).isZero();

        UUID operation = operation(left, left.location, left.staff, program, "PURCHASE", "COMPLETED", null);
        assertThat(count("loyalty.operation", operation)).isEqualTo(1);
        assertViolation(() -> operation(left.org, right.membership, left.location, left.staff, program, "PURCHASE", "COMPLETED", null),
                "23503", "fk_loyalty_operation_membership");
        assertViolation(() -> operation(left.org, UUID.randomUUID(), left.location, left.staff, program, "PURCHASE", "COMPLETED", null),
                "23503", "fk_loyalty_operation_membership");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.operation where organization_id = ? and membership_id = ?",
                Integer.class, left.org, right.membership)).isZero();

        assertViolation(() -> operation(left.org, left.membership, right.location, left.staff, program, "PURCHASE", "COMPLETED", null),
                "23503", "fk_loyalty_operation_location");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.operation where location_id = ? and organization_id = ?",
                Integer.class, right.location, left.org)).isZero();

        assertViolation(() -> operation(left.org, left.membership, left.location, UUID.randomUUID(), program, "PURCHASE", "COMPLETED", null),
                "23503", "fk_loyalty_operation_actor");
        UUID system = operation(left.org, left.membership, null, null, program, "EXPIRE", "COMPLETED", null);
        assertThat(jdbc.queryForObject("""
                select location_id is null and actor_user_id is null
                from loyalty.operation where id = ?
                """, Boolean.class, system)).isTrue();
    }

    @Test
    void ldb18To23ChildRowsStayInsideTheTenant() {
        Shop left = shop();
        Shop right = shop();
        UUID leftProgram = program(left.org, 1);
        UUID rightProgram = program(right.org, 1);
        UUID leftAccount = account(left, "POINTS");
        UUID rightAccount = account(right, "POINTS");
        UUID leftStamps = account(left, "STAMPS");
        UUID rightStamps = account(right, "STAMPS");
        UUID leftOperation = operation(left, left.location, left.staff, leftProgram, "PURCHASE", "COMPLETED", null);
        UUID rightOperation = operation(right, right.location, right.staff, rightProgram, "PURCHASE", "COMPLETED", null);

        assertViolation(() -> operation(left.org, left.membership, left.location, left.staff, rightProgram, "PURCHASE", "COMPLETED", null),
                "23503", "fk_loyalty_op_version");
        assertViolation(() -> cycle(left.org, left.membership, leftStamps, rightProgram, 1),
                "23503", "fk_stamp_cycle_version");

        assertViolation(() -> lot(left.org, left.membership, rightAccount, leftOperation),
                "23503", "fk_points_lot_account");
        assertViolation(() -> lot(left.org, left.membership, leftAccount, rightOperation),
                "23503", "fk_points_lot_operation");
        assertThat(jdbc.queryForObject("select count(*) from loyalty.points_lot where account_id = ?", Integer.class, rightAccount))
                .isZero();

        assertViolation(() -> cycle(left.org, left.membership, rightStamps, leftProgram, 1),
                "23503", "fk_stamp_cycle_account");
        UUID cycle = cycle(left.org, left.membership, leftStamps, leftProgram, 1);
        UUID foreignCycle = cycle(right.org, right.membership, rightStamps, rightProgram, 1);
        assertViolation(() -> reward(left.org, left.membership, leftStamps, foreignCycle, leftOperation),
                "23503", "fk_reward_cycle");
        assertViolation(() -> reward(left.org, right.membership, leftStamps, cycle, leftOperation),
                "23503", "fk_reward_cycle");

        UUID lot = lot(left.org, left.membership, leftAccount, leftOperation);
        assertViolation(() -> ledger(left.org, left.membership, rightOperation, leftAccount, 1, 1, null, null),
                "23503", "fk_ledger_operation");
        assertViolation(() -> ledger(left.org, left.membership, leftOperation, rightAccount, 1, 1, null, null),
                "23503", "fk_ledger_account");
        UUID foreignLot = lot(right.org, right.membership, rightAccount, rightOperation);
        assertViolation(() -> ledger(left.org, left.membership, leftOperation, leftAccount, 1, 1, -1L, foreignLot),
                "23503", "fk_ledger_lot");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, rightAccount)).isZero();

        ledger(left.org, left.membership, leftOperation, leftAccount, 1, 1, null, null);
        UUID otherEntry = ledger(right.org, right.membership, rightOperation, rightAccount, 1, 1, null, null);
        int before = jdbc.queryForObject("select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, leftAccount);
        assertViolation(() -> ledger(left.org, left.membership, leftOperation, leftAccount, 2, 1, null, null, otherEntry, null),
                "23503", "fk_ledger_related");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, leftAccount)).isEqualTo(before);
    }

    @Test
    void ldb24To30HistoryAndProjectionIdentityAreGuarded() {
        Shop shop = shop();
        UUID program = program(shop.org, 1);
        assertViolation(() -> jdbc.update(
                "update loyalty.program_version set version_number = 2 where id = ?", program),
                "23514", "immutable history: loyalty.program_version");
        assertViolation(() -> jdbc.update("delete from loyalty.program_version where id = ?", program),
                "23514", "immutable history: loyalty.program_version");
        assertThat(jdbc.queryForObject(
                "select version_number from loyalty.program_version where id = ?", Integer.class, program)).isEqualTo(1);

        UUID account = account(shop, "POINTS");
        UUID operation = operation(shop, shop.location, shop.staff, program, "PURCHASE", "PENDING", null);
        jdbc.update("""
                update loyalty.operation
                set status = 'COMPLETED', committed_at = clock_timestamp()
                where id = ?
                """, operation);
        assertViolation(() -> jdbc.update("update loyalty.operation set gross_kopeks = 1 where id = ?", operation),
                "P0001", "completed operation cannot be changed");
        assertViolation(() -> jdbc.update("delete from loyalty.operation where id = ?", operation),
                "P0001", "completed operation cannot be deleted");
        assertThat(jdbc.queryForObject(
                "select status from loyalty.operation where id = ?", String.class, operation)).isEqualTo("COMPLETED");

        UUID pending = operation(shop.org, shop.membership, null, null, program, "ADJUST", "PENDING", null,
                "purchase", "first", hash());
        assertViolation(() -> jdbc.update(
                "update loyalty.operation set idempotency_key = 'changed' where id = ?", pending),
                "P0001", "immutable operation command identity");
        assertThat(jdbc.queryForObject(
                "select idempotency_key from loyalty.operation where id = ?", String.class, pending)).isEqualTo("first");

        UUID entry = ledger(shop.org, shop.membership, operation, account, 1, 5, null, null);
        assertViolation(() -> jdbc.update("update loyalty.ledger_entry set account_delta = 9 where id = ?", entry),
                "23514", "immutable history: loyalty.ledger_entry");
        assertViolation(() -> jdbc.update("delete from loyalty.ledger_entry where id = ?", entry),
                "23514", "immutable history: loyalty.ledger_entry");
        assertThat(jdbc.queryForObject(
                "select account_delta from loyalty.ledger_entry where id = ?", Long.class, entry)).isEqualTo(5L);

        UUID lot = lot(shop.org, shop.membership, account, operation);
        jdbc.update("update loyalty.points_lot set remaining_quantity = 40 where id = ?", lot);
        assertThat(jdbc.queryForObject(
                "select remaining_quantity from loyalty.points_lot where id = ?", Long.class, lot)).isEqualTo(40L);
        assertViolation(() -> jdbc.update("update loyalty.points_lot set original_quantity = 10 where id = ?", lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select original_quantity from loyalty.points_lot where id = ?", Long.class, lot)).isEqualTo(100L);

        UUID stamps = account(shop, "STAMPS");
        UUID cycle = cycle(shop.org, shop.membership, stamps, program, 1);
        jdbc.update("update loyalty.stamp_cycle set progress = -2, status = 'REOPENED' where id = ?", cycle);
        assertThat(jdbc.queryForObject(
                "select progress from loyalty.stamp_cycle where id = ?", Long.class, cycle)).isEqualTo(-2L);
        assertViolation(() -> jdbc.update("update loyalty.stamp_cycle set ordinal = 9 where id = ?", cycle),
                "P0001", "immutable stamp_cycle identity");
        assertThat(jdbc.queryForObject(
                "select ordinal from loyalty.stamp_cycle where id = ?", Long.class, cycle)).isEqualTo(1L);

        UUID reward = reward(shop.org, shop.membership, stamps, cycle, operation);
        jdbc.update("update loyalty.reward set status = 'REDEEMED' where id = ?", reward);
        assertThat(jdbc.queryForObject(
                "select status from loyalty.reward where id = ?", String.class, reward)).isEqualTo("REDEEMED");
        assertViolation(() -> jdbc.update("update loyalty.reward set issued_operation_id = ? where id = ?", pending, reward),
                "P0001", "immutable reward identity");
        assertThat(jdbc.queryForObject(
                "select issued_operation_id from loyalty.reward where id = ?", UUID.class, reward)).isEqualTo(operation);
    }

    @Test
    @Timeout(20)
    void ldb31To38UniquenessAndStructuralChecks() throws Exception {
        Shop shop = shop();
        Shop other = shop();
        program(shop.org, 1);
        assertViolation(() -> program(shop.org, 1), "23505", unique("loyalty.program_version", "version_number"));
        assertViolation(() -> jdbc.update("""
                insert into loyalty.program_version (organization_id, version_number, program_type, rules)
                values (?, 0, 'POINTS', '{}'::jsonb)
                """, shop.org), "23514", check("loyalty.program_version", "version_number > 0"));
        assertThat(program(shop.org, 2)).isNotNull();

        account(shop, "POINTS");
        account(shop, "STAMPS");
        assertViolation(() -> account(shop, "POINTS"), "23505", unique("loyalty.account", "asset_type"));

        byte[] hash = hash();
        operation(shop.org, shop.membership, shop.location, shop.staff, null, "PURCHASE", "COMPLETED", null, "purchase", "same", hash);
        assertViolation(() -> operation(shop.org, shop.membership, shop.location, shop.staff, null, "PURCHASE", "PENDING", null, "purchase", "same", hash),
                "23505", "uq_loyalty_operation_idempotency");
        UUID across = operation(other.org, other.membership, other.location, other.staff, null, "PURCHASE", "COMPLETED", null, "purchase", "same", hash);
        assertThat(count("loyalty.operation", across)).isEqualTo(1);
        assertViolation(() -> operation(shop.org, shop.membership, null, null, null, "ADJUST", "PENDING", null, "only-scope", null, null),
                "23514", "ck_loyalty_op_idempotency_pair");
        assertViolation(() -> operation(shop.org, shop.membership, null, null, null, "ADJUST", "PENDING", null, null, "only-key", null),
                "23514", "ck_loyalty_op_idempotency_pair");

        UUID original = operation(shop, shop.location, shop.staff, null, "PURCHASE", "COMPLETED", null);
        operation(shop.org, shop.membership, null, shop.staff, null, "CANCEL", "COMPLETED", original);
        assertViolation(() -> operation(shop.org, shop.membership, null, shop.staff, null, "CANCEL", "COMPLETED", original),
                "23505", "uq_loyalty_single_completed_cancellation");
        assertThat(jdbc.queryForObject("""
                select count(*) from loyalty.operation
                where organization_id = ? and original_operation_id = ? and kind = 'CANCEL' and status = 'COMPLETED'
                """, Integer.class, shop.org, original)).isEqualTo(1);

        UUID stamps = jdbc.queryForObject("""
                select id from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'STAMPS'
                """, UUID.class, shop.org, shop.membership);
        UUID program = jdbc.queryForObject(
                "select id from loyalty.program_version where organization_id = ? and version_number = 1",
                UUID.class, shop.org);
        cycle(shop.org, shop.membership, stamps, program, 1);
        assertViolation(() -> cycle(shop.org, shop.membership, stamps, program, 1),
                "23505", unique("loyalty.stamp_cycle", "ordinal"));
        assertViolation(() -> cycle(shop.org, shop.membership, stamps, program, 0),
                "23514", check("loyalty.stamp_cycle", "ordinal > 0"));
        assertViolation(() -> jdbc.update("""
                insert into loyalty.stamp_cycle (
                    organization_id, account_id, membership_id, program_version_id, ordinal, threshold)
                values (?, ?, ?, ?, 2, 0)
                """, shop.org, stamps, shop.membership, program),
                "23514", check("loyalty.stamp_cycle", "threshold > 0"));

        UUID cycle = jdbc.queryForObject(
                "select id from loyalty.stamp_cycle where account_id = ? and ordinal = 1", UUID.class, stamps);
        reward(shop.org, shop.membership, stamps, cycle, original);
        assertViolation(() -> reward(shop.org, shop.membership, stamps, cycle, original),
                "23505", unique("loyalty.reward", "stamp_cycle_id"));

        UUID points = jdbc.queryForObject("""
                select id from loyalty.account
                where organization_id = ? and membership_id = ? and asset_type = 'POINTS'
                """, UUID.class, shop.org, shop.membership);
        assertViolation(() -> jdbc.update("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 10, 11, clock_timestamp() + interval '1 day', 'ACTIVE')
                """, shop.org, points, shop.membership, original),
                "23514", "ck_points_lot_remaining");
        assertViolation(() -> jdbc.update("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 10, 5, clock_timestamp() + interval '1 day', 'EXPIRED')
                """, shop.org, points, shop.membership, original),
                "23514", "ck_points_lot_inactive_empty");
        assertViolation(() -> jdbc.update("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 10, 0, clock_timestamp() + interval '1 day', 'BROKEN')
                """, shop.org, points, shop.membership, original),
                "23514", check("loyalty.points_lot", "EXPIRED"));

        assertViolation(() -> ledger(shop.org, shop.membership, original, points, 1, 1, 1L, null),
                "23514", "ck_ledger_lotdelta_requires_lot");
        assertViolation(() -> ledger(shop.org, shop.membership, original, points, 0, 1, null, null),
                "23514", check("loyalty.ledger_entry", "account_sequence > 0"));
        UUID first = ledger(shop.org, shop.membership, original, points, 1, 1, null, null);
        assertViolation(() -> ledger(shop.org, shop.membership, original, points, 1, 1, null, null),
                "23505", unique("loyalty.ledger_entry", "account_sequence"));
        assertThat(count("loyalty.ledger_entry", first)).isEqualTo(1);

        String scope = "race-" + UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Boolean> left = pool.submit(() -> insertIdempotent(ready, start, shop, scope));
            Future<Boolean> right = pool.submit(() -> insertIdempotent(ready, start, shop, scope));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int wins = (left.get(10, TimeUnit.SECONDS) ? 1 : 0) + (right.get(10, TimeUnit.SECONDS) ? 1 : 0);
            assertThat(wins).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from loyalty.operation
                where organization_id = ? and idempotency_scope = ? and idempotency_key = 'race'
                """, Integer.class, shop.org, scope)).isEqualTo(1);
    }

    @Test
    void ldb39To42LedgerTriggerProjectsBalanceAndRollsBackInvalidChanges() {
        Shop shop = shop();
        UUID program = program(shop.org, 1);
        UUID account = account(shop, "POINTS");
        UUID operation = operation(shop, null, null, program, "PURCHASE", "COMPLETED", null);
        UUID lot = lot(shop.org, shop.membership, account, operation);
        commit(() -> {
            jdbc.queryForObject("select id from loyalty.account where id = ? for update", UUID.class, account);
            ledger(shop.org, shop.membership, operation, account, 1, 10, -5L, lot);
        });
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, account)).isEqualTo(10L);
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, account)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("select remaining_quantity from loyalty.points_lot where id = ?", Long.class, lot)).isEqualTo(95L);
        assertThat(jdbc.queryForObject("select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, account)).isEqualTo(1);

        Shop sequence = shop();
        UUID sequenceAccount = account(sequence, "POINTS");
        UUID sequenceOperation = operation(sequence, null, null, program(sequence.org, 1), "ADJUST", "COMPLETED", null);
        UUID sequenceLot = lot(sequence.org, sequence.membership, sequenceAccount, sequenceOperation);
        commit(() -> {
            jdbc.queryForObject("select id from loyalty.account where id = ? for update", UUID.class, sequenceAccount);
            ledger(sequence.org, sequence.membership, sequenceOperation, sequenceAccount, 1, 10, -5L, sequenceLot);
        });
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, sequenceAccount)).isEqualTo(10L);
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, sequenceAccount)).isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select remaining_quantity from loyalty.points_lot where id = ?", Long.class, sequenceLot)).isEqualTo(95L);
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, sequenceAccount)).isEqualTo(1);
        assertViolation(() -> commit(() -> {
            jdbc.queryForObject("select id from loyalty.account where id = ? for update", UUID.class, sequenceAccount);
            ledger(sequence.org, sequence.membership, sequenceOperation, sequenceAccount, 4, 7, -3L, sequenceLot);
        }), "23514", "account ledger sequence mismatch");
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, sequenceAccount)).isEqualTo(10L);
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, sequenceAccount)).isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select remaining_quantity from loyalty.points_lot where id = ?", Long.class, sequenceLot)).isEqualTo(95L);
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, sequenceAccount)).isEqualTo(1);

        Shop expiredShop = shop();
        UUID expiredAccount = account(expiredShop, "POINTS");
        UUID expiredOperation = operation(expiredShop, null, null, program(expiredShop.org, 1), "EXPIRE", "COMPLETED", null);
        UUID expiredLot = jdbc.queryForObject("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 20, 12, clock_timestamp() - interval '1 day', 'ACTIVE')
                returning id
                """, UUID.class, expiredShop.org, expiredAccount, expiredShop.membership, expiredOperation);
        assertThat(jdbc.queryForObject(
                "select expires_at < transaction_timestamp() from loyalty.points_lot where id = ?",
                Boolean.class, expiredLot)).isTrue();
        assertViolation(() -> commit(() -> {
            jdbc.queryForObject("select id from loyalty.account where id = ? for update", UUID.class, expiredAccount);
            ledger(expiredShop.org, expiredShop.membership, expiredOperation, expiredAccount, 1, 15, 4L, expiredLot);
        }), "23514", "invalid or expired lot change");
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, expiredAccount)).isZero();
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, expiredAccount)).isZero();
        assertThat(jdbc.queryForObject(
                "select remaining_quantity from loyalty.points_lot where id = ?", Long.class, expiredLot)).isEqualTo(12L);
        assertThat(jdbc.queryForObject("select state from loyalty.points_lot where id = ?", String.class, expiredLot)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, expiredAccount)).isZero();

        Shop inactiveShop = shop();
        UUID inactiveAccount = account(inactiveShop, "POINTS");
        UUID inactiveOperation = operation(inactiveShop, null, null, program(inactiveShop.org, 1), "ADJUST", "COMPLETED", null);
        UUID inactiveLot = jdbc.queryForObject("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 20, 0, clock_timestamp() + interval '10 days', 'REVOKED')
                returning id
                """, UUID.class, inactiveShop.org, inactiveAccount, inactiveShop.membership, inactiveOperation);
        assertThat(jdbc.queryForObject(
                "select expires_at > transaction_timestamp() from loyalty.points_lot where id = ?",
                Boolean.class, inactiveLot)).isTrue();
        assertViolation(() -> commit(() -> {
            jdbc.queryForObject("select id from loyalty.account where id = ? for update", UUID.class, inactiveAccount);
            ledger(inactiveShop.org, inactiveShop.membership, inactiveOperation, inactiveAccount, 1, 9, 6L, inactiveLot);
        }), "23514", "invalid or expired lot change");
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, inactiveAccount)).isZero();
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, inactiveAccount)).isZero();
        assertThat(jdbc.queryForObject(
                "select remaining_quantity from loyalty.points_lot where id = ?", Long.class, inactiveLot)).isZero();
        assertThat(jdbc.queryForObject("select state from loyalty.points_lot where id = ?", String.class, inactiveLot)).isEqualTo("REVOKED");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, inactiveAccount)).isZero();

        Shop debt = shop();
        UUID debtAccount = account(debt, "POINTS");
        UUID debtOperation = operation(debt, null, null, program(debt.org, 1), "ADJUST", "COMPLETED", null);
        UUID first = ledger(debt.org, debt.membership, debtOperation, debtAccount, 1, -4, null, null);
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, debtAccount)).isEqualTo(-4L);
        UUID second = ledger(debt.org, debt.membership, debtOperation, debtAccount, 2, -1, null, null, first, null);
        assertThat(count("loyalty.ledger_entry", second)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, debtAccount)).isEqualTo(2L);
        UUID self = UUID.randomUUID();
        assertViolation(() -> commit(() -> jdbc.update("""
                insert into loyalty.ledger_entry (
                    id, organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, account_sequence, reverses_entry_id)
                values (?, ?, ?, ?, ?, 'POINTS_EARN', 0, 0, 3, ?)
                """, self, debt.org, debt.membership, debtOperation, debtAccount, self)),
                "P0001", "reversed ledger entry must precede current sequence");
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, debtAccount)).isEqualTo(2L);
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, debtAccount)).isEqualTo(2);
        UUID relatedSelf = UUID.randomUUID();
        assertViolation(() -> commit(() -> jdbc.update("""
                insert into loyalty.ledger_entry (
                    id, organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, account_sequence, related_entry_id)
                values (?, ?, ?, ?, ?, 'POINTS_EARN', 0, 6, 3, ?)
                """, relatedSelf, debt.org, debt.membership, debtOperation, debtAccount, relatedSelf)),
                "P0001", "related ledger entry must precede current sequence");
        assertThat(jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, debtAccount)).isEqualTo(-5L);
        assertThat(jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, debtAccount)).isEqualTo(2L);
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, debtAccount)).isEqualTo(2);
        assertThat(count("loyalty.ledger_entry", relatedSelf)).isZero();
    }

    @Test
    void ldb43DomainRowAndOutboxCommitOrRollBackTogether() {
        Shop shop = shop();
        UUID keptEvent = UUID.randomUUID();
        UUID keptProgram = UUID.randomUUID();
        commit(() -> {
            program(shop.org, 1, keptProgram);
            outbox.append(draft(keptEvent, shop.org));
        });
        assertThat(count("loyalty.program_version", keptProgram)).isEqualTo(1);
        assertThat(count("infrastructure.outbox_event", keptEvent)).isEqualTo(1);

        UUID droppedEvent = UUID.randomUUID();
        UUID droppedProgram = UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            program(shop.org, 2, droppedProgram);
            outbox.append(draft(droppedEvent, shop.org));
            status.setRollbackOnly();
        });
        assertThat(count("loyalty.program_version", droppedProgram)).isZero();
        assertThat(count("infrastructure.outbox_event", droppedEvent)).isZero();
    }

    @Test
    void ldb21RewardForeignKeysRejectForeignOperationAndMismatchedAccount() {
        Shop left = shop();
        Shop right = shop();
        UUID leftProgram = program(left.org, 1);
        UUID rightProgram = program(right.org, 1);
        UUID leftStamps = account(left, "STAMPS");
        UUID leftPoints = account(left, "POINTS");
        UUID cycle = cycle(left.org, left.membership, leftStamps, leftProgram, 1);
        UUID leftOperation = operation(left, left.location, left.staff, leftProgram, "PURCHASE", "COMPLETED", null);
        UUID rightOperation = operation(right, right.location, right.staff, rightProgram, "PURCHASE", "COMPLETED", null);
        UUID otherMembership = anotherMembership(left.org);
        UUID otherOperation = operation(left.org, otherMembership, left.location, left.staff, leftProgram, "PURCHASE", "COMPLETED", null);

        assertViolation(() -> reward(left.org, left.membership, leftStamps, cycle, rightOperation),
                "23503", "fk_reward_issued_op");
        assertThat(rewards(cycle)).isZero();

        assertViolation(() -> insertReward(left.org, left.membership, leftStamps, cycle, leftOperation, rightOperation),
                "23503", "fk_reward_redeemed_op");
        assertThat(rewards(cycle)).isZero();

        assertViolation(() -> reward(left.org, left.membership, leftPoints, cycle, leftOperation),
                "23503", "fk_reward_cycle");
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.reward where account_id = ?", Integer.class, leftPoints)).isZero();
        assertThat(rewards(cycle)).isZero();

        assertViolation(() -> reward(left.org, otherMembership, leftStamps, cycle, otherOperation),
                "23503", "fk_reward_cycle");
        assertThat(rewards(cycle)).isZero();
    }

    @Test
    void ldb22And23SameOrganizationMembershipAndForeignReversal() {
        Shop shop = shop();
        UUID program = program(shop.org, 1);
        UUID account = account(shop, "POINTS");
        UUID otherMembership = anotherMembership(shop.org);
        UUID ownOperation = operation(shop, shop.location, shop.staff, program, "PURCHASE", "COMPLETED", null);
        UUID otherOperation = operation(shop.org, otherMembership, shop.location, shop.staff, program, "PURCHASE", "COMPLETED", null);

        assertViolation(() -> ledger(shop.org, otherMembership, otherOperation, account, 1, 5, null, null),
                "23503", "fk_ledger_account");
        assertThat(ledgerCount(account)).isZero();
        assertThat(balance(account)).isZero();
        assertThat(version(account)).isZero();

        assertViolation(() -> ledger(shop.org, shop.membership, otherOperation, account, 1, 5, null, null),
                "23503", "fk_ledger_operation");
        assertThat(ledgerCount(account)).isZero();
        assertThat(balance(account)).isZero();
        assertThat(version(account)).isZero();
        assertThat(count("loyalty.operation", ownOperation)).isEqualTo(1);

        Shop left = shop();
        Shop right = shop();
        UUID leftAccount = account(left, "POINTS");
        UUID rightAccount = account(right, "POINTS");
        UUID leftOperation = operation(left, null, null, program(left.org, 1), "ADJUST", "COMPLETED", null);
        UUID rightOperation = operation(right, null, null, program(right.org, 1), "ADJUST", "COMPLETED", null);
        ledger(left.org, left.membership, leftOperation, leftAccount, 1, 1, null, null);
        UUID rightEntry = ledger(right.org, right.membership, rightOperation, rightAccount, 1, 1, null, null);
        assertViolation(() -> ledger(left.org, left.membership, leftOperation, leftAccount, 2, 1, null, null, null, rightEntry),
                "23503", "fk_ledger_reversal");
        assertThat(ledgerCount(leftAccount)).isEqualTo(1);
        assertThat(balance(leftAccount)).isEqualTo(1L);
        assertThat(version(leftAccount)).isEqualTo(1L);
    }

    @Test
    void ldb24To30RemainingIdentityMutationsAreRejected() {
        Shop shop = shop();
        Shop other = shop();
        UUID program = program(shop.org, 1);
        assertViolation(() -> jdbc.update(
                "update loyalty.program_version set rules = '{\"earn\":2}'::jsonb where id = ?", program),
                "23514", "immutable history: loyalty.program_version");
        assertThat(jdbc.queryForObject(
                "select rules->>'earn' from loyalty.program_version where id = ?", String.class, program)).isEqualTo("1");

        UUID completed = operation(shop, shop.location, shop.staff, program, "PURCHASE", "COMPLETED", null);
        byte[] originalHash = hash();
        UUID pending = operation(shop.org, shop.membership, null, null, program, "ADJUST", "PENDING", null,
                "purchase", "held", originalHash);
        assertViolation(() -> jdbc.update(
                "update loyalty.operation set idempotency_scope = 'changed-scope' where id = ?", pending),
                "P0001", "immutable operation command identity");
        assertThat(jdbc.queryForObject(
                "select idempotency_scope from loyalty.operation where id = ?", String.class, pending)).isEqualTo("purchase");
        assertViolation(() -> jdbc.update(
                "update loyalty.operation set request_hash = ? where id = ?", hash(), pending),
                "P0001", "immutable operation command identity");
        assertThat(jdbc.queryForObject(
                "select request_hash from loyalty.operation where id = ?", byte[].class, pending)).isEqualTo(originalHash);
        assertViolation(() -> jdbc.update(
                "update loyalty.operation set original_operation_id = ? where id = ?", completed, pending),
                "P0001", "immutable operation command identity");
        assertThat(jdbc.queryForObject(
                "select original_operation_id is null from loyalty.operation where id = ?",
                Boolean.class, pending)).isTrue();

        UUID points = account(shop, "POINTS");
        UUID stamps = account(shop, "STAMPS");
        UUID alternateOperation = operation(shop, null, null, program, "ADJUST", "COMPLETED", null);
        UUID lot = lot(shop.org, shop.membership, points, completed);
        UUID otherMembership = anotherMembership(shop.org);
        String expiresAt = jdbc.queryForObject("select expires_at::text from loyalty.points_lot where id = ?", String.class, lot);
        String createdAt = jdbc.queryForObject("select created_at::text from loyalty.points_lot where id = ?", String.class, lot);
        assertViolation(() -> jdbc.update(
                "update loyalty.points_lot set origin_operation_id = ? where id = ?", alternateOperation, lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select origin_operation_id from loyalty.points_lot where id = ?", UUID.class, lot)).isEqualTo(completed);
        assertViolation(() -> jdbc.update(
                "update loyalty.points_lot set expires_at = expires_at + interval '1 day' where id = ?", lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select expires_at::text from loyalty.points_lot where id = ?", String.class, lot)).isEqualTo(expiresAt);
        assertViolation(() -> jdbc.update(
                "update loyalty.points_lot set created_at = created_at + interval '1 second' where id = ?", lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select created_at::text from loyalty.points_lot where id = ?", String.class, lot)).isEqualTo(createdAt);
        assertViolation(() -> jdbc.update(
                "update loyalty.points_lot set account_id = ? where id = ?", stamps, lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select account_id from loyalty.points_lot where id = ?", UUID.class, lot)).isEqualTo(points);
        assertViolation(() -> jdbc.update(
                "update loyalty.points_lot set membership_id = ? where id = ?", otherMembership, lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select membership_id from loyalty.points_lot where id = ?", UUID.class, lot)).isEqualTo(shop.membership);
        assertViolation(() -> jdbc.update(
                "update loyalty.points_lot set organization_id = ? where id = ?", other.org, lot),
                "P0001", "immutable points_lot identity");
        assertThat(jdbc.queryForObject(
                "select organization_id from loyalty.points_lot where id = ?", UUID.class, lot)).isEqualTo(shop.org);
        UUID replacementLot = UUID.randomUUID();
        assertViolation(() -> jdbc.update("update loyalty.points_lot set id = ? where id = ?", replacementLot, lot),
                "P0001", "immutable points_lot identity");
        assertThat(count("loyalty.points_lot", lot)).isEqualTo(1);
        assertThat(count("loyalty.points_lot", replacementLot)).isZero();

        UUID laterProgram = program(shop.org, 2);
        UUID firstCycle = cycle(shop.org, shop.membership, stamps, program, 1);
        assertViolation(() -> jdbc.update(
                "update loyalty.stamp_cycle set program_version_id = ? where id = ?", laterProgram, firstCycle),
                "P0001", "immutable stamp_cycle identity");
        assertThat(jdbc.queryForObject(
                "select program_version_id from loyalty.stamp_cycle where id = ?", UUID.class, firstCycle)).isEqualTo(program);
        assertViolation(() -> jdbc.update("update loyalty.stamp_cycle set threshold = 3 where id = ?", firstCycle),
                "P0001", "immutable stamp_cycle identity");
        assertThat(jdbc.queryForObject(
                "select threshold from loyalty.stamp_cycle where id = ?", Integer.class, firstCycle)).isEqualTo(8);

        UUID secondCycle = cycle(shop.org, shop.membership, stamps, program, 2);
        UUID reward = reward(shop.org, shop.membership, stamps, firstCycle, completed);
        String issuedAt = jdbc.queryForObject("select issued_at::text from loyalty.reward where id = ?", String.class, reward);
        assertViolation(() -> jdbc.update(
                "update loyalty.reward set stamp_cycle_id = ? where id = ?", secondCycle, reward),
                "P0001", "immutable reward identity");
        assertThat(jdbc.queryForObject(
                "select stamp_cycle_id from loyalty.reward where id = ?", UUID.class, reward)).isEqualTo(firstCycle);
        assertViolation(() -> jdbc.update(
                "update loyalty.reward set issued_at = issued_at + interval '1 second' where id = ?", reward),
                "P0001", "immutable reward identity");
        assertThat(jdbc.queryForObject(
                "select issued_at::text from loyalty.reward where id = ?", String.class, reward)).isEqualTo(issuedAt);
        assertViolation(() -> jdbc.update("update loyalty.reward set account_id = ? where id = ?", points, reward),
                "P0001", "immutable reward identity");
        assertThat(jdbc.queryForObject(
                "select account_id from loyalty.reward where id = ?", UUID.class, reward)).isEqualTo(stamps);
        assertViolation(() -> jdbc.update(
                "update loyalty.reward set membership_id = ? where id = ?", otherMembership, reward),
                "P0001", "immutable reward identity");
        assertThat(jdbc.queryForObject(
                "select membership_id from loyalty.reward where id = ?", UUID.class, reward)).isEqualTo(shop.membership);
        assertViolation(() -> jdbc.update(
                "update loyalty.reward set organization_id = ? where id = ?", other.org, reward),
                "P0001", "immutable reward identity");
        assertThat(jdbc.queryForObject(
                "select organization_id from loyalty.reward where id = ?", UUID.class, reward)).isEqualTo(shop.org);
        UUID replacementReward = UUID.randomUUID();
        assertViolation(() -> jdbc.update("update loyalty.reward set id = ? where id = ?", replacementReward, reward),
                "P0001", "immutable reward identity");
        assertThat(count("loyalty.reward", reward)).isEqualTo(1);
        assertThat(count("loyalty.reward", replacementReward)).isZero();
    }

    @Test
    void ldb33MissingRequestHashAndLdb37NegativeRemainingAndLdb38LotWithoutDelta() {
        Shop shop = shop();
        UUID program = program(shop.org, 1);
        UUID account = account(shop, "POINTS");
        UUID purchase = operation(shop, shop.location, shop.staff, program, "PURCHASE", "COMPLETED", null);

        assertViolation(() -> operation(shop.org, shop.membership, null, null, null, "ADJUST", "PENDING", null,
                "purchase", "missing-hash", null),
                "23514", "ck_loyalty_op_idempotency_pair");
        assertThat(jdbc.queryForObject("""
                select count(*) from loyalty.operation
                where organization_id = ? and idempotency_key = 'missing-hash'
                """, Integer.class, shop.org)).isZero();

        assertViolation(() -> jdbc.update("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at, state)
                values (?, ?, ?, ?, 10, -1, clock_timestamp() + interval '1 day', 'ACTIVE')
                """, shop.org, account, shop.membership, purchase),
                "23514", check("loyalty.points_lot", "remaining_quantity >= 0"));
        assertThat(jdbc.queryForObject(
                "select count(*) from loyalty.points_lot where account_id = ?", Integer.class, account)).isZero();

        UUID lot = lot(shop.org, shop.membership, account, purchase);
        assertViolation(() -> ledger(shop.org, shop.membership, purchase, account, 1, 4, null, lot),
                "23514", "ck_ledger_lotdelta_requires_lot");
        assertThat(ledgerCount(account)).isZero();
        assertThat(balance(account)).isZero();
        assertThat(jdbc.queryForObject(
                "select remaining_quantity from loyalty.points_lot where id = ?", Long.class, lot)).isEqualTo(100L);
    }

    private boolean insertIdempotent(CountDownLatch ready, CountDownLatch start, Shop shop, String scope) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            return false;
        }
        try {
            operation(shop.org, shop.membership, null, shop.staff, null, "PURCHASE", "COMPLETED", null, scope, "race", hash());
            return true;
        } catch (DataAccessException ex) {
            PSQLException psql = psql(ex);
            assertThat(psql.getSQLState()).isEqualTo("23505");
            assertThat(psql.getServerErrorMessage().getConstraint()).isEqualTo("uq_loyalty_operation_idempotency");
            return false;
        }
    }

    private Shop shop() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UUID staff = jdbc.queryForObject("""
                insert into identity.staff_user (username_normalized, password_hash)
                values (?, ?)
                returning id
                """, UUID.class, "ldb" + suffix, PASSWORD_HASH);
        UUID org = jdbc.queryForObject("""
                insert into organizations.organization
                    (inn, legal_name, display_name, contact_name, contact_email, timezone_id, applicant_user_id)
                values ('7707083893', 'Legal', 'Display', 'Contact', ?, 'Europe/Moscow', ?)
                returning id
                """, UUID.class, suffix + "@b.test", staff);
        UUID location = jdbc.queryForObject("""
                insert into organizations.location (organization_id, name, address_text)
                values (?, 'Shop', 'Street 1')
                returning id
                """, UUID.class, org);
        byte[] hmac = new byte[32];
        ThreadLocalRandom.current().nextBytes(hmac);
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(cipher);
        UUID customer = jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
        UUID membership = jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                returning id
                """, UUID.class, org, customer);
        return new Shop(org, staff, customer, membership, location);
    }

    private UUID anotherMembership(UUID org) {
        byte[] hmac = new byte[32];
        ThreadLocalRandom.current().nextBytes(hmac);
        byte[] cipher = new byte[29];
        ThreadLocalRandom.current().nextBytes(cipher);
        UUID customer = jdbc.queryForObject("""
                insert into customers.customer
                    (phone_lookup_hmac, phone_ciphertext, phone_crypto_key_version, phone_verified_at, status)
                values (?, ?, 1, clock_timestamp(), 'ACTIVE')
                returning id
                """, UUID.class, hmac, cipher);
        return jdbc.queryForObject("""
                insert into customers.membership (organization_id, customer_id, state)
                values (?, ?, 'ACTIVE')
                returning id
                """, UUID.class, org, customer);
    }

    private UUID program(UUID org, int version) {
        return program(org, version, UUID.randomUUID());
    }

    private UUID program(UUID org, int version, UUID id) {
        jdbc.update("""
                insert into loyalty.program_version (id, organization_id, version_number, program_type, rules)
                values (?, ?, ?, 'POINTS', '{"earn":1}'::jsonb)
                """, id, org, version);
        return id;
    }

    private UUID account(Shop shop, String asset) {
        return account(shop.org, shop.membership, asset);
    }

    private UUID account(UUID org, UUID membership, String asset) {
        return jdbc.queryForObject("""
                insert into loyalty.account (organization_id, membership_id, asset_type)
                values (?, ?, ?)
                returning id
                """, UUID.class, org, membership, asset);
    }

    private UUID operation(Shop shop, UUID location, UUID actor, UUID program, String kind, String status, UUID original) {
        return operation(shop.org, shop.membership, location, actor, program, kind, status, original, null, null, null);
    }

    private UUID operation(
            UUID org, UUID membership, UUID location, UUID actor, UUID program,
            String kind, String status, UUID original) {
        return operation(org, membership, location, actor, program, kind, status, original, null, null, null);
    }

    private UUID operation(
            UUID org, UUID membership, UUID location, UUID actor, UUID program,
            String kind, String status, UUID original, String scope, String key, byte[] hash) {
        return jdbc.queryForObject("""
                insert into loyalty.operation (
                    organization_id, membership_id, location_id, actor_user_id, program_version_id,
                    kind, status, committed_at, original_operation_id,
                    idempotency_scope, idempotency_key, request_hash)
                values (?, ?, ?, ?, ?, ?, ?, case when ? = 'COMPLETED' then clock_timestamp() else null end,
                        ?, ?, ?, ?)
                returning id
                """, UUID.class, org, membership, location, actor, program, kind, status, status, original, scope, key, hash);
    }

    private UUID lot(UUID org, UUID membership, UUID account, UUID operation) {
        return jdbc.queryForObject("""
                insert into loyalty.points_lot (
                    organization_id, account_id, membership_id, origin_operation_id,
                    original_quantity, remaining_quantity, expires_at)
                values (?, ?, ?, ?, 100, 100, clock_timestamp() + interval '30 days')
                returning id
                """, UUID.class, org, account, membership, operation);
    }

    private UUID cycle(UUID org, UUID membership, UUID account, UUID program, long ordinal) {
        return jdbc.queryForObject("""
                insert into loyalty.stamp_cycle (
                    organization_id, account_id, membership_id, program_version_id, ordinal, threshold)
                values (?, ?, ?, ?, ?, 8)
                returning id
                """, UUID.class, org, account, membership, program, ordinal);
    }

    private UUID reward(UUID org, UUID membership, UUID account, UUID cycle, UUID operation) {
        return jdbc.queryForObject("""
                insert into loyalty.reward (
                    organization_id, account_id, membership_id, stamp_cycle_id, issued_operation_id)
                values (?, ?, ?, ?, ?)
                returning id
                """, UUID.class, org, account, membership, cycle, operation);
    }

    private void insertReward(UUID org, UUID membership, UUID account, UUID cycle, UUID issued, UUID redeemed) {
        jdbc.update("""
                insert into loyalty.reward (
                    organization_id, account_id, membership_id, stamp_cycle_id,
                    issued_operation_id, redeemed_operation_id)
                values (?, ?, ?, ?, ?, ?)
                """, org, account, membership, cycle, issued, redeemed);
    }

    private UUID ledger(UUID org, UUID membership, UUID operation, UUID account, long sequence, long delta, Long lotDelta, UUID lot) {
        return ledger(org, membership, operation, account, sequence, delta, lotDelta, lot, null, null);
    }

    private UUID ledger(
            UUID org, UUID membership, UUID operation, UUID account, long sequence, long delta,
            Long lotDelta, UUID lot, UUID related, UUID reverses) {
        return jdbc.queryForObject("""
                insert into loyalty.ledger_entry (
                    organization_id, membership_id, operation_id, account_id, entry_type,
                    nominal_quantity, account_delta, lot_delta, points_lot_id, account_sequence,
                    related_entry_id, reverses_entry_id)
                values (?, ?, ?, ?, 'POINTS_EARN', 0, ?, ?, ?, ?, ?, ?)
                returning id
                """, UUID.class, org, membership, operation, account, delta, lotDelta, lot, sequence, related, reverses);
    }

    private void commit(Runnable work) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> work.run());
    }

    private OutboxEventDraft draft(UUID eventId, UUID organizationId) {
        return new OutboxEventDraft(
                eventId,
                organizationId,
                "pr004.test",
                "loyalty.operation",
                eventId,
                "loyalty.operation.completed",
                1,
                json.readTree("{\"amount\":1}"),
                null);
    }

    private void assertViolation(Runnable action, String sqlState, String constraintOrMessage) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).isInstanceOf(DataAccessException.class);
        PSQLException psql = psql(thrown);
        assertThat(psql.getSQLState()).isEqualTo(sqlState);
        String constraint = psql.getServerErrorMessage() == null ? null : psql.getServerErrorMessage().getConstraint();
        if (constraint != null) {
            assertThat(constraint).isEqualTo(constraintOrMessage);
        } else {
            assertThat(psql.getServerErrorMessage().getMessage()).contains(constraintOrMessage);
        }
    }

    private static PSQLException psql(Throwable error) {
        PSQLException found = null;
        Throwable current = error;
        while (current != null) {
            if (current instanceof PSQLException psql) {
                found = psql;
            }
            current = current.getCause();
        }
        if (found == null) {
            throw new AssertionError("PostgreSQL error was not reported");
        }
        return found;
    }

    private String unique(String table, String fragment) {
        return jdbc.queryForObject("""
                select conname from pg_constraint
                where conrelid = ?::regclass and contype = 'u'
                  and pg_get_constraintdef(oid) ilike ?
                """, String.class, table, "%" + fragment + "%");
    }

    private String check(String table, String fragment) {
        return jdbc.queryForObject("""
                select conname from pg_constraint
                where conrelid = ?::regclass and contype = 'c'
                  and pg_get_constraintdef(oid) ilike ?
                limit 1
                """, String.class, table, "%" + fragment + "%");
    }

    private int count(String table, UUID id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id);
    }

    private int rewards(UUID cycle) {
        return jdbc.queryForObject(
                "select count(*) from loyalty.reward where stamp_cycle_id = ?", Integer.class, cycle);
    }

    private int ledgerCount(UUID account) {
        return jdbc.queryForObject(
                "select count(*) from loyalty.ledger_entry where account_id = ?", Integer.class, account);
    }

    private long balance(UUID account) {
        return jdbc.queryForObject("select balance from loyalty.account where id = ?", Long.class, account);
    }

    private long version(UUID account) {
        return jdbc.queryForObject("select version from loyalty.account where id = ?", Long.class, account);
    }

    private static byte[] hash() {
        byte[] value = new byte[32];
        ThreadLocalRandom.current().nextBytes(value);
        return value;
    }

    private static String sha1(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(path)));
    }

    /**
     * Registered HTTP handlers stay off the loyalty packages. The manual purchase
     * controller is the reviewed exception: its own type and method signatures stay
     * clear, and the one concrete hop may see only {@code loyalty.api} command types.
     * Executors, ledger writers, and JDBC loyalty types remain forbidden on that hop.
     */
    private void assertRegisteredHop(String label, Class<?> controller) {
        List<String> hop = oneHopExposure(controller);
        if (controller == dev.loyalty.platform.purchase.ManualPurchaseController.class) {
            assertThat(hop).as(label).isNotEmpty().allMatch(type -> type.startsWith("dev.loyalty.platform.loyalty.api."));
            return;
        }
        assertThat(hop).as(label).isEmpty();
    }

    private List<String> oneHopExposure(Class<?> controller) {
        return oneHopExposure(controller, this::singleSpringImplementation);
    }

    private static List<String> oneHopExposure(Class<?> controller, Function<Class<?>, Class<?>> concrete) {
        List<String> hits = new ArrayList<>();
        for (Class<?> collaborator : collaboratorTypes(controller)) {
            if (isLoyaltyType(collaborator)) {
                continue;
            }
            Class<?> implementation = concrete.apply(collaborator);
            if (implementation == AmbiguousSpringTarget.class) {
                hits.add("ambiguous-spring-target:" + collaborator.getName());
                continue;
            }
            if (implementation == UnresolvedSpringTarget.class || isJdkProxyClass(implementation)) {
                hits.add("unresolved-spring-target:" + collaborator.getName());
                continue;
            }
            if (implementation == null || implementation.isInterface()
                    || Modifier.isAbstract(implementation.getModifiers())) {
                continue;
            }
            hits.addAll(loyaltyExposure(implementation));
        }
        return hits;
    }

    private Class<?> singleSpringImplementation(Class<?> type) {
        if (!type.isInterface() && !Modifier.isAbstract(type.getModifiers())) {
            return type;
        }
        String[] names = applicationContext.getBeanNamesForType(type);
        if (names.length == 0) {
            return null;
        }
        if (names.length > 1) {
            return AmbiguousSpringTarget.class;
        }
        return targetClassOfUniqueBean(names[0]);
    }

    private Class<?> targetClassOfUniqueBean(String beanName) {
        Object bean = applicationContext.getBean(beanName);
        Class<?> target = AopUtils.getTargetClass(bean);
        boolean unresolvedProxy = AopUtils.isJdkDynamicProxy(bean)
                && (target == null || target.isInterface() || isJdkProxyClass(target) || target == bean.getClass());
        if (target == null || target.isInterface() || isJdkProxyClass(target) || unresolvedProxy) {
            return UnresolvedSpringTarget.class;
        }
        return ClassUtils.getUserClass(target);
    }

    private static boolean isJdkProxyClass(Class<?> type) {
        return type != null && Proxy.isProxyClass(type);
    }

    private static List<Class<?>> collaboratorTypes(Class<?> controller) {
        Class<?> user = ClassUtils.getUserClass(controller);
        List<Class<?>> types = new ArrayList<>();
        for (Field field : user.getDeclaredFields()) {
            addRaw(types, field.getGenericType());
        }
        for (Constructor<?> constructor : user.getDeclaredConstructors()) {
            for (Type parameter : constructor.getGenericParameterTypes()) {
                addRaw(types, parameter);
            }
        }
        return types;
    }

    private static void addRaw(List<Class<?>> types, Type type) {
        Class<?> raw = rawClass(type);
        if (raw == null || raw.isPrimitive() || raw.getName().startsWith("java.")) {
            return;
        }
        types.add(raw);
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz.isArray() ? clazz.getComponentType() : clazz;
        }
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> raw) {
            return raw;
        }
        return null;
    }

    private static List<String> loyaltyExposure(Class<?> type) {
        Class<?> user = ClassUtils.getUserClass(type);
        List<String> hits = new ArrayList<>();
        if (isLoyaltyType(user)) {
            hits.add(user.getName());
        }
        for (Field field : user.getDeclaredFields()) {
            if (isLoyaltyType(field.getGenericType())) {
                hits.add(typeName(field.getGenericType()));
            }
        }
        for (Constructor<?> constructor : user.getDeclaredConstructors()) {
            for (Type parameter : constructor.getGenericParameterTypes()) {
                if (isLoyaltyType(parameter)) {
                    hits.add(typeName(parameter));
                }
            }
        }
        for (Method method : user.getDeclaredMethods()) {
            hits.addAll(methodExposure(method));
        }
        return hits;
    }

    private static List<String> methodExposure(Method method) {
        List<String> hits = new ArrayList<>();
        if (isLoyaltyType(method.getGenericReturnType())) {
            hits.add(typeName(method.getGenericReturnType()));
        }
        for (Type parameter : method.getGenericParameterTypes()) {
            if (isLoyaltyType(parameter)) {
                hits.add(typeName(parameter));
            }
        }
        return hits;
    }

    private static boolean isLoyaltyType(Type type) {
        if (type instanceof Class<?> clazz) {
            if (clazz.isArray()) {
                return isLoyaltyType(clazz.getComponentType());
            }
            Package pkg = clazz.getPackage();
            return pkg != null && pkg.getName().startsWith("dev.loyalty.platform.loyalty");
        }
        if (type instanceof ParameterizedType parameterized) {
            if (isLoyaltyType(parameterized.getRawType())) {
                return true;
            }
            for (Type argument : parameterized.getActualTypeArguments()) {
                if (isLoyaltyType(argument)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String typeName(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz.getName();
        }
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> raw) {
            return raw.getName();
        }
        return type.getTypeName();
    }

    private static final class AmbiguousSpringTarget {
    }

    private static final class UnresolvedSpringTarget {
    }

    private static final class SyntheticPurchaseController {
        @SuppressWarnings("unused")
        private final PointsPurchaseExecutor purchases = null;

        @SuppressWarnings("unused")
        void purchase(PointsPurchaseCommand command) {
        }
    }

    private record Shop(UUID org, UUID staff, UUID customer, UUID membership, UUID location) {
    }
}
