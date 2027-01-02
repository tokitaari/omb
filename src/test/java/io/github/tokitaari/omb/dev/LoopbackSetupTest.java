package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.ConfigRules;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.SmbConnection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The DPCU loopback test setup agrees. {@code config/loopback-test.yml} defines the six routes of
 * the three loopback pairs. Each route has its own dead-letter queue on the messaging system of its
 * pair. {@code dev/loopback-setup.sh} (checked through its {@code --dry-run} output) and
 * {@code dev/servicebus-emulator.json} create each share, queue, alias, exchange, topic and
 * subscription that the routes use. See docs/testing/test-catalog.md (T-82).
 */
class LoopbackSetupTest {

    private static final Path CONFIG = Path.of("config/loopback-test.yml");
    private static final Path SCRIPT = Path.of("dev/loopback-setup.sh");

    private static OmbProperties config;
    private static String dryRun;

    @BeforeAll
    static void load() throws Exception {
        ConfigCodec.Result result = new ConfigCodec().read(Files.readString(CONFIG), ConfigFormat.YAML);
        assertThat(result.errors()).as("errors in " + CONFIG).isEmpty();
        config = result.config();
        dryRun = runScript("--dry-run");
    }

    @Test
    void configDefinesTheSixLoopbackRoutes() {
        Map<String, String> routes = new LinkedHashMap<>();
        for (BridgeRouteDefinition route : config.routes()) {
            routes.put(route.id(), describe(route.source()) + " -> " + describe(route.target()));
        }

        assertThat(routes).containsExactly(
                Map.entry("DPCU1-smb-to-ibm", "smb smb_to_DPCU1 -> ibmmq ibm_to_DPCU1"),
                Map.entry("DPCU1-ibm-to-smb", "ibmmq ibm_from_DPCU1 -> smb smb_from_DPCU1"),
                Map.entry("DPCU2-smb-to-rabbit", "smb smb_to_DPCU2 -> rabbitmq exchange rabbit_to_DPCU2"),
                Map.entry("DPCU2-rabbit-to-smb", "rabbitmq rabbit_from_DPCU2 -> smb smb_from_DPCU2"),
                Map.entry("DPCU3-smb-to-asb", "smb smb_to_DPCU3 -> servicebus topic asb_to_DPCU3"),
                Map.entry("DPCU3-asb-to-smb",
                        "servicebus topic asb_to_DPCU3 subscription asb_from_DPCU3 -> smb smb_from_DPCU3"));
    }

    @Test
    void deadLetterQueuesAreOnTheSystemOfEachPairAndOnlyTheRabbitMqPairSharesOne() {
        Map<String, String> deadLetters = new LinkedHashMap<>();
        for (BridgeRouteDefinition route : config.routes()) {
            deadLetters.put(route.id(), describe(route.deadLetter()));
        }

        assertThat(deadLetters).containsExactly(
                Map.entry("DPCU1-smb-to-ibm", "ibmmq ibm_dlq_to_DPCU1"),
                Map.entry("DPCU1-ibm-to-smb", "ibmmq ibm_dlq_from_DPCU1"),
                Map.entry("DPCU2-smb-to-rabbit", "rabbitmq rabbit_dlq_DPCU2"),
                Map.entry("DPCU2-rabbit-to-smb", "rabbitmq rabbit_dlq_DPCU2"),
                Map.entry("DPCU3-smb-to-asb", "servicebus asb_dlq_to_DPCU3"),
                Map.entry("DPCU3-asb-to-smb", "servicebus asb_dlq_from_DPCU3"));
        // Both setups stay tested: pair 2 shares one queue, the others keep one queue per route.
        io.github.tokitaari.omb.config.DeadLetterSharing sharing =
                io.github.tokitaari.omb.config.DeadLetterSharing.of(config.routes());
        assertThat(sharing.sharedWith("DPCU2-smb-to-rabbit")).containsExactly("DPCU2-rabbit-to-smb");
        assertThat(List.of("DPCU1-smb-to-ibm", "DPCU1-ibm-to-smb", "DPCU3-smb-to-asb", "DPCU3-asb-to-smb"))
                .allSatisfy(id -> assertThat(sharing.isShared(id)).as(id).isFalse());
    }

    @Test
    void everyRouteGivesUpAfterAFewRedeliveriesSoFailedMessagesReachTheDeadLetterQueue() {
        for (BridgeRouteDefinition route : config.routes()) {
            assertThat(route.redelivery().maxRedeliveries()).as(route.id()).isEqualTo(3);
        }
    }

    @Test
    void eachSmbEndpointUsesItsOwnShareOfTheLocalSamba() {
        Map<String, SmbConnection> smb = config.smb();

        assertThat(smb).containsOnlyKeys("smb_to_DPCU1", "smb_from_DPCU1", "smb_to_DPCU2", "smb_from_DPCU2",
                "smb_to_DPCU3", "smb_from_DPCU3");
        smb.forEach((name, connection) -> {
            assertThat(connection.share()).as(name).isEqualTo(name);
            assertThat(connection.host()).as(name).isEqualTo("localhost");
            assertThat(connection.port()).as(name).isEqualTo(1445);
        });
        for (BridgeRouteDefinition route : config.routes()) {
            for (EndpointDefinition endpoint : List.of(route.source(), route.target())) {
                if (endpoint.type().name().equals("SMB")) {
                    assertThat(endpoint.directory()).as(route.id()).isEqualTo("/");
                }
            }
        }
    }

    @Test
    void configPassesTheEditorRulesSoItCanBeLoadedThroughTheApi() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("OMB_LOOPBACK_SMB_PASSWORD", "omb-secret")
                .withProperty("OMB_LOOPBACK_SB_CONNECTION", "Endpoint=sb://localhost:5673;UseDevelopmentEmulator=true;");

        assertThat(new ConfigRules(environment).check(config)).isEmpty();
    }

    @Test
    void scriptCreatesEverySmbShareThatTheConfigUses() {
        for (String share : config.smb().keySet()) {
            assertThat(dryRun).contains("[" + share + "]", "path = /loopback/" + share);
        }
        // The shares work also on a folder without extended attributes, such as a folder of
        // Docker Desktop on macOS (T-249). The global settings of the image use fruit and streams_xattr.
        assertThat(dryRun).contains("    vfs objects =\n", "    ea support = no", "    store dos attributes = no");
        // smbd of the Samba image does not use /etc/samba/smb.conf. Without --configfile, smbcontrol warns.
        assertThat(dryRun).contains("smbcontrol --configfile=/etc/samba.conf smbd reload-config");
        // The samba image writes its configuration some seconds after the start (T-274).
        assertThat(dryRun.indexOf("wait for /etc/samba.conf in the samba container")).isNotNegative()
                .isLessThan(dryRun.indexOf("[smb_to_DPCU1]"));
    }

    @Test
    void scriptCreatesTheIbmMqQueuesTheAliasAndTheAuthorities() {
        // The queue manager starts some time after the container (T-247).
        assertThat(dryRun.indexOf("wait for queue manager QM1")).isNotNegative()
                .isLessThan(dryRun.indexOf("DEFINE QLOCAL('ibm_to_DPCU1')"));
        assertThat(dryRun).contains(
                "DEFINE QLOCAL('ibm_to_DPCU1') DEFPSIST(YES) REPLACE",
                "DEFINE QALIAS('ibm_from_DPCU1') TARGET('ibm_to_DPCU1') DEFPSIST(YES) REPLACE");
        for (String queue : ibmQueues()) {
            assertThat(dryRun).contains("PROFILE('" + queue + "') OBJTYPE(QUEUE) PRINCIPAL('app') AUTHADD(BROWSE,GET,INQ,PUT)");
            if (queue.contains("_dlq_")) {
                assertThat(dryRun).contains("DEFINE QLOCAL('" + queue + "') DEFPSIST(YES) REPLACE");
            }
        }
    }

    @Test
    void scriptCreatesTheRabbitMqExchangeBoundToTheQueueAndTheDeadLetterQueues() {
        // The management API answers some seconds after the container reports healthy.
        assertThat(dryRun.indexOf("wait for GET /api/overview")).isNotNegative()
                .isLessThan(dryRun.indexOf("PUT /api/queues/"));
        assertThat(dryRun).contains(
                "PUT /api/exchanges/%2F/rabbit_to_DPCU2 {\"type\":\"fanout\",\"durable\":true}",
                "POST /api/bindings/%2F/e/rabbit_to_DPCU2/q/rabbit_from_DPCU2");
        for (BridgeRouteDefinition route : config.routes()) {
            for (EndpointDefinition endpoint : List.of(route.source(), route.target(), route.deadLetter())) {
                if (endpoint.type().name().equals("RABBITMQ") && endpoint.queue() != null) {
                    assertThat(dryRun).contains("PUT /api/queues/%2F/" + endpoint.queue() + " {\"durable\":true}");
                }
            }
        }
    }

    @Test
    void emulatorDefinesTheServiceBusTopicSubscriptionAndDeadLetterQueues() throws IOException {
        JsonNode namespace = JsonMapper.builder().build()
                .readTree(Files.readString(Path.of("dev/servicebus-emulator.json")))
                .get("UserConfig").get("Namespaces").get(0);
        List<String> queues = new ArrayList<>();
        namespace.get("Queues").forEach(q -> queues.add(q.get("Name").asString()));
        List<String> subscriptions = new ArrayList<>();
        namespace.get("Topics").forEach(t -> t.get("Subscriptions")
                .forEach(s -> subscriptions.add(t.get("Name").asString() + "/" + s.get("Name").asString())));

        assertThat(queues).contains("asb_dlq_to_DPCU3", "asb_dlq_from_DPCU3");
        assertThat(subscriptions).contains("asb_to_DPCU3/asb_from_DPCU3");
    }

    /** T-280: strict order on Service Bus needs sessions, also after a restart of the bridge. */
    @Test
    void theServiceBusPairUsesSessions() throws IOException {
        for (BridgeRouteDefinition route : config.routes()) {
            if (route.id().equals("DPCU3-smb-to-asb")) {
                assertThat(route.target().sessions()).isTrue();
            }
            if (route.id().equals("DPCU3-asb-to-smb")) {
                assertThat(route.source().sessions()).isTrue();
            }
        }
        JsonNode topics = JsonMapper.builder().build()
                .readTree(Files.readString(Path.of("dev/servicebus-emulator.json")))
                .get("UserConfig").get("Namespaces").get(0).get("Topics");
        List<Boolean> requiresSession = new ArrayList<>();
        topics.forEach(t -> t.get("Subscriptions").forEach(sub -> {
            if (sub.get("Name").asString().equals("asb_from_DPCU3")) {
                requiresSession.add(sub.get("Properties").get("RequiresSession").asBoolean());
            }
        }));
        assertThat(requiresSession).containsExactly(true);
        // The routes of the load test and of the network fault VM use the same Service Bus entities.
        for (String file : List.of("dev/loadtest/routes-retry-forever.yml", "dev/netfault/omb-vm-vars.yml")) {
            assertThat(Files.readAllLines(Path.of(file))).as(file)
                    .filteredOn(line -> line.contains("topic: asb_to_DPCU3")).hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("sessions: true"));
        }
    }

    @Test
    void dryRunChangesNothingAndRejectsUnknownOptions() throws Exception {
        assertThat(dryRun).startsWith("# dry run");
        Process unknown = new ProcessBuilder("bash", SCRIPT.toString(), "--bogus").redirectErrorStream(true).start();
        String output = new String(unknown.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(unknown.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(unknown.exitValue()).isEqualTo(2);
        assertThat(output).contains("unknown option: --bogus", "Usage:");
    }

    @Test
    void scriptUsesNoBashFeaturesThatMacOsBash32Lacks() throws IOException {
        // macOS ships bash 3.2: no associative arrays, negative array indexes, case conversion,
        // mapfile/readarray or |&, and its date has no %N.
        List<String> lines = Files.readAllLines(SCRIPT);
        Map<String, String> unsupported = new LinkedHashMap<>();
        unsupported.put("declare -A", "associative array");
        unsupported.put("local -A", "associative array");
        unsupported.put("[-1]", "negative array index");
        unsupported.put(",,}", "lower-case expansion");
        unsupported.put("^^}", "upper-case expansion");
        unsupported.put("mapfile", "mapfile");
        unsupported.put("readarray", "readarray");
        unsupported.put("|&", "|&");
        unsupported.put("&>>", "&>>");
        unsupported.put("%N", "GNU date %N");
        List<String> found = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.trim().startsWith("#")) {
                continue;
            }
            for (Map.Entry<String, String> feature : unsupported.entrySet()) {
                if (line.contains(feature.getKey())) {
                    found.add("line " + (i + 1) + ": " + feature.getValue() + ": " + line.trim());
                }
            }
        }

        assertThat(found).isEmpty();
    }

    @Test
    void scriptStartedWithAnotherShellRunsItselfAgainWithBash() throws Exception {
        // zsh (default on macOS) or sh started explicitly: the script must still run under bash.
        Process process = new ProcessBuilder("sh", SCRIPT.toString(), "--dry-run").redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        assertThat(output).isEqualTo(dryRun);
    }

    @Test
    void commentPastedIntoZshIsExplainedInsteadOfJustRejected() throws Exception {
        // zsh passes "# comment" on the command line to the command as arguments.
        Process process = new ProcessBuilder("bash", SCRIPT.toString(), "#", "prints", "the", "next", "steps")
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isEqualTo(2);
        assertThat(output).contains("unknown option: #", "zsh", "without the comment");
    }

    @Test
    void hintForAStoppedServicePrintsTheCommandOnItsOwnLineWithoutQuotes(@TempDir Path bin) throws Exception {
        // A command in quotes at the end of a sentence is copied with its closing quote, and zsh
        // then waits at "quote>". A fake docker reports that no service is running.
        Path docker = bin.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\nexit 0\n");
        docker.toFile().setExecutable(true);
        ProcessBuilder builder = new ProcessBuilder("bash", SCRIPT.toString()).redirectErrorStream(true);
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isEqualTo(1);
        assertThat(output.lines().map(String::strip))
                .contains("docker compose --profile servicebus up -d")
                .noneMatch(line -> line.contains("'docker compose"));
    }

    @Test
    void zshCommentHintPrintsTheCommandOnItsOwnLineWithoutQuotes() throws Exception {
        Process process = new ProcessBuilder("bash", SCRIPT.toString(), "#").redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(output.lines().map(String::strip)).contains("setopt interactivecomments")
                .noneMatch(line -> line.contains("'setopt"));
    }

    private List<String> ibmQueues() {
        List<String> queues = new ArrayList<>();
        for (BridgeRouteDefinition route : config.routes()) {
            for (EndpointDefinition endpoint : List.of(route.source(), route.target(), route.deadLetter())) {
                if (endpoint.type().name().equals("IBMMQ")) {
                    queues.add(endpoint.queue());
                }
            }
        }
        return queues;
    }

    private static String describe(EndpointDefinition endpoint) {
        String type = endpoint.type().name().toLowerCase();
        return switch (endpoint.type()) {
            case SMB, SFTP -> type + " " + endpoint.connection();
            case IBMMQ -> type + " " + endpoint.queue();
            case RABBITMQ -> endpoint.exchange().isEmpty()
                    ? type + " " + endpoint.queue()
                    : type + " exchange " + endpoint.exchange();
            case SERVICEBUS -> endpoint.topic() == null
                    ? type + " " + endpoint.queue()
                    : type + " topic " + endpoint.topic()
                            + (endpoint.subscription() == null ? "" : " subscription " + endpoint.subscription());
        };
    }

    private static String runScript(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }
}
