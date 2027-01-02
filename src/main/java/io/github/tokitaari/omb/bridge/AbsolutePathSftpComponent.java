package io.github.tokitaari.omb.bridge;

import java.net.URI;
import java.util.Map;

import org.apache.camel.component.file.GenericFileEndpoint;
import org.apache.camel.component.file.remote.SftpRemoteFile;
import org.apache.camel.component.file.remote.mina.MinaSftpComponent;
import org.apache.camel.component.file.remote.mina.MinaSftpComponentConfigurer;
import org.apache.camel.component.file.remote.mina.MinaSftpConfiguration;
import org.apache.camel.component.file.remote.mina.MinaSftpEndpoint;
import org.apache.camel.component.file.remote.mina.MinaSftpEndpointConfigurer;
import org.apache.camel.spi.PropertyConfigurer;

/**
 * The SFTP component of Camel 4.24, with one change: it keeps an absolute path. The component of
 * Camel removes the first {@code /}, so the path becomes relative to the login directory. The bridge
 * then writes into a wrong folder. {@code SftpBridgeIT} tests absolute paths.
 * <p>
 * Registered as the bean {@code mina-sftp}, so all {@code mina-sftp:} URIs use it.
 */
public class AbsolutePathSftpComponent extends MinaSftpComponent {

    /** Camel finds the generated configurers only by the class of its own component. */
    private final PropertyConfigurer componentConfigurer = new MinaSftpComponentConfigurer();
    private final PropertyConfigurer endpointConfigurer = new MinaSftpEndpointConfigurer();

    @Override
    public PropertyConfigurer getComponentPropertyConfigurer() {
        return componentConfigurer;
    }

    @Override
    public PropertyConfigurer getEndpointPropertyConfigurer() {
        return endpointConfigurer;
    }

    @Override
    protected GenericFileEndpoint<SftpRemoteFile> buildFileEndpoint(String uri, String remaining,
            Map<String, Object> parameters) throws Exception {
        int options = uri.indexOf('?');
        // The constructor removes one slash: mina-sftp:host:22//data gives /data.
        MinaSftpConfiguration configuration =
                new MinaSftpConfiguration(new URI(options < 0 ? uri : uri.substring(0, options)));
        return new MinaSftpEndpoint(uri, this, configuration);
    }
}
