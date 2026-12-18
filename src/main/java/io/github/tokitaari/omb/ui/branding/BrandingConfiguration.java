package io.github.tokitaari.omb.ui.branding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.info.GitProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Loads the customer branding one time at the start. Incorrect settings stop the start. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BrandingProperties.class)
public class BrandingConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(BrandingConfiguration.class);

    @Bean
    Branding branding(BrandingProperties properties, ObjectProvider<BuildProperties> build,
            ObjectProvider<GitProperties> git) {
        BuildProperties info = build.getIfAvailable();
        String version = info != null ? info.getVersion() : BrandingConfiguration.class.getPackage().getImplementationVersion();
        GitProperties commit = git.getIfAvailable();
        if (version != null && commit != null && commit.getShortCommitId() != null) {
            // Builds between two releases carry the same version; the commit tells them apart.
            version = version + " (" + commit.getShortCommitId() + ")";
        }
        Branding branding = Branding.load(properties, version);
        branding.warnings().forEach(warning -> LOG.warn("Branding: {}", warning));
        return branding;
    }
}
