package io.github.tokitaari.omb.config;

import java.util.List;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationPropertiesBindHandlerAdvisor;
import org.springframework.boot.context.properties.bind.AbstractBindHandler;
import org.springframework.boot.context.properties.bind.BindContext;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Ignores a connection when only password variables from the environment belong to it.
 *
 * <p>A connection refers to its password with a variable such as {@code ${OMB_SMB_NAS_PASSWORD}}.
 * Spring also reads this variable as the setting {@code omb.smb.nas.password}. When the connection
 * is in the database, or is not there yet, Spring makes a connection that has only a password. Such
 * a connection is not valid, and the bridge does not start.
 *
 * <p>A connection with at least one other setting, or with a setting from a file, does not change.
 * Thus the start still stops when a connection is not complete.
 */
public class PasswordVariables implements ConfigurationPropertiesBindHandlerAdvisor {

    /** The settings that hold connections by name. */
    private static final Set<ConfigurationPropertyName> CONNECTIONS = Set.of(
            ConfigurationPropertyName.of("omb.smb"),
            ConfigurationPropertyName.of("omb.servicebus"),
            ConfigurationPropertyName.of("omb.rabbitmq.connections"),
            ConfigurationPropertyName.of("omb.ibmmq.connections"));

    @Override
    public BindHandler apply(BindHandler bindHandler) {
        return new AbstractBindHandler(bindHandler) {
            @Override
            public <T> Bindable<T> onStart(ConfigurationPropertyName name, Bindable<T> target, BindContext context) {
                // Null tells Spring to skip the element, so the map gets no entry.
                return onlyPasswordVariables(name, context) ? null : super.onStart(name, target, context);
            }
        };
    }

    private static boolean onlyPasswordVariables(ConfigurationPropertyName name, BindContext context) {
        if (name.isEmpty() || !CONNECTIONS.contains(name.getParent())) {
            return false;
        }
        boolean found = false;
        for (ConfigurationPropertySource source : context.getSources()) {
            if (!(source instanceof IterableConfigurationPropertySource iterable)) {
                continue;
            }
            List<ConfigurationPropertyName> settings = iterable.stream()
                    .filter(setting -> name.equals(setting) || name.isAncestorOf(setting)).toList();
            if (settings.isEmpty()) {
                continue;
            }
            if (!(source.getUnderlyingSource() instanceof SystemEnvironmentPropertySource)
                    || !settings.stream().allMatch(PasswordVariables::isPassword)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean isPassword(ConfigurationPropertyName setting) {
        return setting.getLastElement(Form.UNIFORM).endsWith("password");
    }
}
