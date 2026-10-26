package dev.loyalty.platform.bootstrap;

import java.io.IOException;
import java.io.StringReader;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.postgresql.Driver;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.util.StringUtils;

public final class ProductionProfileGuard implements EnvironmentPostProcessor, Ordered {

    static final String HIKARI_CONFIGURATION_FILE = "hikaricp.configurationFile";

    static final Set<String> LOCAL_PASSWORDS = Set.of(
            "loyalty",
            "postgres",
            "password",
            "test",
            "change-me-local-only"
    );

    private static final String[] FORBIDDEN_CREDENTIAL_SOURCES = {
            "spring.datasource.hikari.username",
            "spring.datasource.hikari.password",
            "spring.datasource.hikari.data-source-properties.user",
            "spring.datasource.hikari.data-source-properties.password",
            "spring.datasource.hikari.data-source-properties.sslpassword",
            "spring.flyway.url",
            "spring.flyway.user",
            "spring.flyway.password",
            "spring.flyway.jdbc-properties.user",
            "spring.flyway.jdbc-properties.password",
            "spring.flyway.jdbc-properties.sslpassword"
    };

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        rejectUnsafeProduction(environment);
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    static void rejectUnsafeProduction(ConfigurableEnvironment environment) {
        if (!environment.matchesProfiles("prod")) {
            return;
        }
        if (environment.matchesProfiles("local") || environment.matchesProfiles("test")) {
            throw new IllegalStateException("Profile prod cannot be combined with local or test");
        }
        if (environment.getProperty("app.security.dev-credentials-enabled", Boolean.class, false)) {
            throw new IllegalStateException("Dev credentials are forbidden when profile prod is active");
        }
        if (environment.getProperty("loyalty.channels.external-wallet.enabled", Boolean.class, false)) {
            throw new IllegalStateException("External wallet channel stays closed");
        }
        if (StringUtils.hasText(environment.getProperty("loyalty.channels.web.subject.organization-id"))
                || StringUtils.hasText(environment.getProperty("loyalty.channels.web.subject.membership-id"))) {
            throw new IllegalStateException("Web card demo subject is forbidden in production");
        }
        if (environment.getProperty("loyalty.customer.registration.sms-otp.enabled", Boolean.class, false)) {
            throw new IllegalStateException("SMS OTP has no verifier and stays closed");
        }
        String phoneKey = environment.getProperty("loyalty.customer.phone-key");
        if ("ERERERERERERERERERERERERERERERERERERERERERE=".equals(phoneKey)
                || (environment.getProperty("loyalty.customer.registration.enabled", Boolean.class, false)
                && !productionPhoneKey(phoneKey))) {
            throw new IllegalStateException("Customer phone key must be a production secret");
        }
        rejectHikariConfigurationFile(environment);
        rejectRawCredentialSources(environment);
        Iterable<ConfigurationPropertySource> sources = ConfigurationPropertySources.get(environment);
        rejectForbiddenCredentialSources(sources);
        rejectScalarDriverProperties(sources, "spring.datasource.hikari.data-source-properties");
        rejectScalarDriverProperties(sources, "spring.flyway.jdbc-properties");

        DataSourceProperties dataSource = bind(environment, "spring.datasource", DataSourceProperties.class);
        FlywayProperties flyway = bind(environment, "spring.flyway", FlywayProperties.class);
        rejectJdbcUrl(dataSource.getUrl(), "spring.datasource.url");
        rejectJdbcUrl(configurationValue(sources, "spring.datasource.hikari.jdbc-url"), "spring.datasource.hikari.jdbc-url");
        if (StringUtils.hasText(flyway.getUrl())) {
            throw new IllegalStateException("Production forbids credential source spring.flyway.url");
        }
        rejectDriverProperties(flyway.getJdbcProperties(), "spring.flyway.jdbc-properties");

        if (!StringUtils.hasText(dataSource.getUsername()) || !StringUtils.hasText(dataSource.getPassword())) {
            throw new IllegalStateException(
                    "Production datasource username and password must be supplied and must not be a local default");
        }
        if (LOCAL_PASSWORDS.contains(dataSource.getPassword())) {
            throw new IllegalStateException(
                    "Production datasource password must be supplied and must not be a local default");
        }
    }

    private static boolean productionPhoneKey(String phoneKey) {
        if (!StringUtils.hasText(phoneKey) || "ERERERERERERERERERERERERERERERERERERERERERE=".equals(phoneKey)) {
            return false;
        }
        try {
            byte[] decoded = java.util.Base64.getDecoder().decode(phoneKey.trim());
            return decoded.length == 32;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static final ConfigurationPropertyName HIKARI_DRIVER_PROPERTIES =
            ConfigurationPropertyName.of("spring.datasource.hikari.data-source-properties");

    private static final ConfigurationPropertyName FLYWAY_DRIVER_PROPERTIES =
            ConfigurationPropertyName.of("spring.flyway.jdbc-properties");

    private static void rejectRawCredentialSources(ConfigurableEnvironment environment) {
        for (PropertySource<?> propertySource : environment.getPropertySources()) {
            if (!(propertySource instanceof EnumerablePropertySource<?> enumerable)
                    || ConfigurationPropertySources.isAttachedConfigurationPropertySource(propertySource)) {
                continue;
            }
            for (String rawName : enumerable.getPropertyNames()) {
                Object value = enumerable.getProperty(rawName);
                if (value == null) {
                    continue;
                }
                ConfigurationPropertyName adapted = adapt(rawName);
                if (adapted == null) {
                    continue;
                }
                for (String forbidden : FORBIDDEN_CREDENTIAL_SOURCES) {
                    if (adapted.equals(ConfigurationPropertyName.of(forbidden))) {
                        throw new IllegalStateException("Production forbids credential source " + forbidden);
                    }
                }
                if (adapted.equals(HIKARI_DRIVER_PROPERTIES)) {
                    rejectDriverPropertyValue(value, "spring.datasource.hikari.data-source-properties");
                } else if (adapted.equals(FLYWAY_DRIVER_PROPERTIES)) {
                    rejectDriverPropertyValue(value, "spring.flyway.jdbc-properties");
                }
            }
        }
    }

    private static ConfigurationPropertyName adapt(String rawName) {
        if (!StringUtils.hasText(rawName)) {
            return null;
        }
        if (ConfigurationPropertyName.isValid(rawName)) {
            return ConfigurationPropertyName.of(rawName);
        }
        char separator = rawName.indexOf('_') >= 0 ? '_' : '.';
        try {
            return ConfigurationPropertyName.adapt(rawName, separator);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static void rejectHikariConfigurationFile(ConfigurableEnvironment environment) {
        if (System.getProperty(HIKARI_CONFIGURATION_FILE) != null
                || environment.getProperty(HIKARI_CONFIGURATION_FILE) != null) {
            throw new IllegalStateException("Production forbids Hikari configurationFile");
        }
    }

    private static void rejectForbiddenCredentialSources(Iterable<ConfigurationPropertySource> sources) {
        for (String logicalName : FORBIDDEN_CREDENTIAL_SOURCES) {
            if (configurationProperty(sources, logicalName) != null) {
                throw new IllegalStateException("Production forbids credential source " + logicalName);
            }
        }
    }

    private static void rejectScalarDriverProperties(Iterable<ConfigurationPropertySource> sources, String logicalName) {
        ConfigurationProperty property = configurationProperty(sources, logicalName);
        if (property == null || property.getValue() == null) {
            return;
        }
        rejectDriverPropertyValue(property.getValue(), logicalName);
    }

    private static void rejectDriverProperties(Map<String, String> properties, String source) {
        if (properties == null || properties.isEmpty()) {
            return;
        }
        rejectDriverPropertyValue(properties, source);
    }

    private static void rejectDriverPropertyValue(Object value, String source) {
        Properties properties = new Properties();
        if (value instanceof Properties existing) {
            properties.putAll(existing);
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                properties.setProperty(String.valueOf(entry.getKey()), entry.getValue() == null ? "" : String.valueOf(entry.getValue()));
            }
        } else {
            try {
                properties.load(new StringReader(value.toString()));
            } catch (IOException ex) {
                throw new IllegalStateException("Production forbids unreadable driver properties at " + source);
            }
        }
        for (String key : properties.stringPropertyNames()) {
            if (isDriverCredential(key)) {
                throw new IllegalStateException("Production forbids credential source " + source);
            }
        }
    }

    private static void rejectJdbcUrl(String url, String source) {
        if (!StringUtils.hasText(url)) {
            return;
        }
        if (!url.regionMatches(true, 0, "jdbc:postgresql:", 0, "jdbc:postgresql:".length())) {
            throw new IllegalStateException("Production forbids a non-PostgreSQL URL at " + source);
        }
        int scheme = url.indexOf("://");
        if (scheme >= 0) {
            int path = url.indexOf('/', scheme + 3);
            String authority = path < 0 ? url.substring(scheme + 3) : url.substring(scheme + 3, path);
            if (authority.contains("@")) {
                throw new IllegalStateException("Production forbids credentials in " + source);
            }
        }
        Properties parsed = Driver.parseURL(url, null);
        if (parsed == null) {
            throw new IllegalStateException("Production forbids an unreadable PostgreSQL URL at " + source);
        }
        for (String key : parsed.stringPropertyNames()) {
            if (isDriverCredential(key) && parsed.getProperty(key) != null) {
                throw new IllegalStateException("Production forbids credentials in " + source);
            }
        }
    }

    private static boolean isDriverCredential(String key) {
        String normalized = key.toLowerCase(Locale.ROOT);
        return "user".equals(normalized) || "password".equals(normalized) || "sslpassword".equals(normalized);
    }

    private static ConfigurationProperty configurationProperty(
            Iterable<ConfigurationPropertySource> sources, String logicalName) {
        ConfigurationPropertyName name = ConfigurationPropertyName.of(logicalName);
        for (ConfigurationPropertySource source : sources) {
            ConfigurationProperty property = source.getConfigurationProperty(name);
            if (property != null) {
                return property;
            }
        }
        return null;
    }

    private static String configurationValue(Iterable<ConfigurationPropertySource> sources, String logicalName) {
        ConfigurationProperty property = configurationProperty(sources, logicalName);
        if (property == null || property.getValue() == null) {
            return null;
        }
        return property.getValue().toString();
    }

    private static <T> T bind(ConfigurableEnvironment environment, String prefix, Class<T> type) {
        try {
            return Binder.get(environment).bind(prefix, type).orElseGet(() -> newInstance(type));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Production could not bind " + prefix);
        }
    }

    private static <T> T newInstance(Class<T> type) {
        try {
            return type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Production could not bind " + type.getSimpleName());
        }
    }
}
