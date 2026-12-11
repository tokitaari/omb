package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Route expressions (filter, transform, file-name) may only use message data, not secrets or code.
 * See docs/testing/test-catalog.md (T-141).
 */
class ExpressionPolicyTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "${body}", "$simple{body}", "${in.body}", "${bodyAs(String)}", "${body} != 'skip'",
            "${body} startsWith 'keep'", "${header.type} == 'order'", "${headers.type} in 'a,b'",
            "${in.header.name}", "${header[my-key]}", "${header.name}.txt", "msg-${header.CamelSpringRabbitmqMessageId}.txt",
            "report-$simple{date:now:yyyy}-$simple{header.CamelSpringRabbitmqMessageId}.txt",
            "delivery-$simple{date:now:yyyyMMdd-HHmmssSSS}.txt", "${date:header.sent:HH:mm}",
            "${date-with-timezone:now:Europe/Berlin:yyyy-MM-dd}", "${body.substring(5)}", "${body.substring(0, 3)}",
            "$simple{body.toUpperCase()}", "${body.replace('a', 'b').trim()}", "${header.name.toLowerCase()}",
            "${body.length()} > 10", "${messageId}", "${id}", "${exchangeId}", "${routeId}", "${uuid}",
            "${messageTimestamp}", "plain-name.txt", "", "${body} regex '^[0-9]+$'"})
    void allowsMessageData(String expression) {
        assertThat(ExpressionPolicy.check("omb.routes[0].transform", expression)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "${env:RABBITMQ_PASSWORD}", "$simple{env:RABBITMQ_PASSWORD}", "${sysenv.OMB_DB_PASSWORD}",
            "${sys.user.home}", "${properties:spring.datasource.password}", "${bean:dataSource.connection}",
            "${ref:dataSource}", "${camelContext.name}", "${exchange.context.registry}", "${type:java.io.File.separator}",
            "${body.getClass().forName('java.lang.Runtime')}", "${header.x.getClass()}", "${body.class.name}",
            "${exchangeProperty.secret}", "${body.substring(${header.n})}", "a ${header.x} b ${env:X}",
            "${exception.stacktrace}", "${bodyAs(java.io.File)}", "${date:now.getClass:yyyy}", "${variable.x}",
            "${body.wait()}", "${body.notify}"})
    void refusesSecretsAndCode(String expression) {
        assertThat(ExpressionPolicy.check("omb.routes[0].transform", expression))
                .singleElement().asString().startsWith("omb.routes[0].transform: ");
    }

    @org.junit.jupiter.api.Test
    void theErrorNamesTheRefusedPartAndWhatIsAllowed() {
        assertThat(ExpressionPolicy.check("omb.routes[2].filter", "${header.a} == ${env:X}"))
                .containsExactly("omb.routes[2].filter: ${env:X} is not allowed. Expressions may only use body,"
                        + " header.<name>, headers.<name>, date:, messageId, exchangeId, routeId, uuid,"
                        + " messageTimestamp and the string methods " + ExpressionPolicy.METHODS_TEXT + ".");
    }

    @org.junit.jupiter.api.Test
    void checksFilterTransformAndFileNameOfEveryRoute() {
        ConfigCodec.Result read = new ConfigCodec().read("""
                omb:
                  smb:
                    nas: {host: nas.example, share: Shared, username: omb}
                  routes:
                    - id: ok
                      source: {type: rabbitmq, queue: a}
                      target: {type: rabbitmq, queue: b}
                      filter: "${header.type} == 'order'"
                    - id: bad
                      source: {type: rabbitmq, queue: c}
                      target: {type: smb, connection: nas, directory: out, file-name: "${sys.user.home}.txt"}
                      filter: "${env:X} == 'a'"
                      transform: "${camelContext.name}"
                """, ConfigFormat.YAML);
        assertThat(read.errors()).isEmpty();
        assertThat(ExpressionPolicy.check(read.config())).extracting(e -> e.substring(0, e.indexOf(':')))
                .containsExactly("omb.routes[1].filter", "omb.routes[1].transform", "omb.routes[1].target.file-name");
    }
}
