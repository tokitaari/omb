package io.github.tokitaari.omb.ui.branding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Loads the customer branding once at start-up; invalid settings stop the start. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BrandingProperties.class)
public class BrandingConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(BrandingConfiguration.class);

    @Bean
    Branding branding(BrandingProperties properties, ObjectProvider<BuildProperties> build) {
        BuildProperties info = build.getIfAvailable();
        String version = info != null ? info.getVersion() : BrandingConfiguration.class.getPackage().getImplementationVersion();
        Branding branding = Branding.load(properties, version);
        branding.warnings().forEach(warning -> LOG.warn("Branding: {}", warning));
        return branding;
    }
}
