package org.igniterealtime.openfire.integration.federation;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Manages the test environment for federated XMPP integration tests.
 *
 * This environment consists of:
 * - Two Openfire XMPP servers in a federated configuration
 * - Two PostgreSQL databases (one for each server)
 * - Custom network configuration for server-to-server communication
 * - Pre-configured users and chat rooms on each server
 *
 * The environment is managed through Docker Compose, using configurations from
 * https://github.com/surevine/openfire-docker-compose which is included as a
 * Git submodule. This provides the container definitions, networking setup,
 * and base configuration for the federated environment.
 *
 * Local SQL overlays and additional configuration files are applied on top of
 * the base setup to customize it for integration testing.
 *
 * The system property {@value #S2S_AUTHENTICATION_PROPERTY} selects how the servers authenticate to each other:
 * {@code dialback} (the default), with server-to-server TLS disabled, or {@code sasl-external}, with TLS enabled and
 * dialback disabled, so that the servers authenticate with the certificates of the federation environment.
 *
 * When the system property {@value #STREAM_MANAGEMENT_PROPERTY} is {@code true}, both servers use Stream Management
 * (XEP-0198) with resumption on their server-to-server connections.
 *
 * When Stream Management is enabled, or the system property {@value #RELAY_PROPERTY} is {@code true}, each server
 * reaches the other through a relay: a Toxiproxy container on the network of the federated environment. A test can make
 * the relay drop what it relays ({@link #dropRelayed(String, RelayDirection)}), break the connections through it
 * ({@link #breakRelayedConnections()}), or take the link between the servers down and up again ({@link #cutRelay()},
 * {@link #restoreRelay()}), or hold back everything it relays without closing anything, a silent network failure
 * ({@link #holdRelayed()}, {@link #releaseRelayed()}).
 *
 * A test can also stop or kill one server and start it again ({@link #stopServer(String)}, {@link #killServer(String)},
 * {@link #startServer(String)}): its container is stopped (or killed) and started, so that it keeps its database and
 * its files.
 *
 * When the system property {@value #FMUC_PROPERTY} is {@code true}, both servers have FMUC (XEP-0289, federated MUC)
 * enabled, and room {@code muc2} on the first server is federated with room {@code muc4} on the second. Rooms
 * {@code muc1} and {@code muc3} are not federated. The plugins in the directory that
 * {@value #FMUC_PLUGIN_DIRECTORY_PROPERTY} names are then installed on both servers.
 */
public class FederatedTestEnvironment {
    private static final Logger logger = LoggerFactory.getLogger(FederatedTestEnvironment.class);
    private static boolean initialized = false;

    /**
     * The system property that selects how the servers authenticate to each other: {@code dialback} or
     * {@code sasl-external}.
     */
    public static final String S2S_AUTHENTICATION_PROPERTY = "openfire.it.s2s-authentication";

    // The SQL overlay that configures each way of authenticating, and the name under which it is copied.
    private static final String DIALBACK_OVERLAY = "disable-starttls.sql";
    private static final String SASL_EXTERNAL_OVERLAY = "sasl-external.sql";
    private static final String OVERLAY_TARGET = "zz-s2s-authentication.sql";

    /**
     * The system property that, when {@code true}, enables Stream Management with resumption on server-to-server
     * connections, and routes them through the relay container.
     */
    public static final String STREAM_MANAGEMENT_PROPERTY = "openfire.it.stream-management";

    // The SQL overlay that enables Stream Management on both servers, and its target.
    private static final String STREAM_MANAGEMENT_OVERLAY = "stream-management.sql";
    private static final String STREAM_MANAGEMENT_OVERLAY_TARGET = "zz-stream-management.sql";

    /**
     * The system property that, when {@code true}, routes the server-to-server connections through the relay container
     * without enabling Stream Management. Stream Management always uses the relay.
     */
    public static final String RELAY_PROPERTY = "openfire.it.s2s-relay";

    // The SQL, written for each server, that points the server at the relay for its connections to the other server.
    private static final String RELAY_OVERLAY_TARGET = "zz-s2s-relay.sql";

    /**
     * The system property that, when {@code true}, enables FMUC (XEP-0289) on both servers and federates room
     * {@code muc2} on the first server with room {@code muc4} on the second.
     */
    public static final String FMUC_PROPERTY = "openfire.it.fmuc";

    // The SQL overlay that enables FMUC and federates the rooms, and its target. The same script is applied to both
    // servers: each of its room updates matches a room on one server only.
    private static final String FMUC_OVERLAY = "fmuc.sql";
    private static final String FMUC_OVERLAY_TARGET = "zz-fmuc.sql";

    /**
     * The system property that names a directory of Openfire plugins (jar files) to install on both servers when
     * {@value #FMUC_PROPERTY} is {@code true}. The Maven profile {@code fmuc} sets it to a directory to which it copies
     * the Monitoring plugin, which provides Message Archive Management (XEP-0313) on MUC rooms.
     */
    public static final String FMUC_PLUGIN_DIRECTORY_PROPERTY = "openfire.it.fmuc.plugin-directory";

    // Where a plugin is installed in an Openfire container (the image links Openfire's plugin directory to it), and the
    // Openfire log in which the server reports having loaded it.
    private static final String CONTAINER_PLUGIN_DIRECTORY = "/var/lib/openfire/plugins/";
    private static final String CONTAINER_LOG = "/var/log/openfire/openfire.log";

    // Time for both servers to find and load the installed plugins. Openfire looks for new plugins every 20 seconds.
    private static final Duration PLUGIN_LOAD_WAIT = Duration.ofMinutes(2);

    // The start of the domain of each server's conference service.
    private static final String CONFERENCE_SUBDOMAIN = "conference.";

    /**
     * The domain of the external component (XEP-0114) that the FMUC tests connect to the second server, to act as a room
     * on another FMUC node ({@link FakeFmucNode}). When {@value #FMUC_PROPERTY} is {@code true}, the second server
     * accepts external components with the secret {@link #FMUC_PEER_COMPONENT_SECRET}, and the first server reaches this
     * domain through the relay, as it reaches the second server's conference service.
     */
    public static final String FMUC_PEER_COMPONENT_DOMAIN = "fmuc-peer." + FederatedTestEnvironment.XMPP2_DOMAIN;

    /**
     * The secret with which the external component of {@link #FMUC_PEER_COMPONENT_DOMAIN} authenticates (XEP-0114
     * handshake) to the second server.
     */
    public static final String FMUC_PEER_COMPONENT_SECRET = "fmuc-peer-secret";

    // The SQL, written for the second server only, that enables external components with that secret.
    private static final String COMPONENT_OVERLAY_TARGET = "zz-fmuc-peer-component.sql";

    // The port on which Openfire accepts external components (XEP-0114), inside the container. The federated environment
    // does not publish it, so the relay forwards a port on the host to it (see startRelay), with a proxy of its own that
    // the methods that break the link between the servers leave alone.
    private static final int COMPONENT_PORT = 5275;
    private static final String COMPONENT_PROXY = "fmuc-peer-component";
    private static InetSocketAddress componentAddress;

    // The rooms that the FMUC overlay federates, and the unfederated rooms, on the conference service of each server.
    public static final String FEDERATED_ROOM_1 = "muc2@" + CONFERENCE_SUBDOMAIN + FederatedTestEnvironment.XMPP1_DOMAIN;
    public static final String FEDERATED_ROOM_2 = "muc4@" + CONFERENCE_SUBDOMAIN + FederatedTestEnvironment.XMPP2_DOMAIN;
    public static final String UNFEDERATED_ROOM_1 = "muc1@" + CONFERENCE_SUBDOMAIN + FederatedTestEnvironment.XMPP1_DOMAIN;
    public static final String UNFEDERATED_ROOM_2 = "muc3@" + CONFERENCE_SUBDOMAIN + FederatedTestEnvironment.XMPP2_DOMAIN;

    // The containers of the federated environment, as Docker Compose names them, and the services they run.
    private static final String COMPOSE_PROJECT = "openfire";
    private static final Map<String, String> SERVICES = Map.of(FederatedTestEnvironment.XMPP1_DOMAIN, "xmpp1", FederatedTestEnvironment.XMPP2_DOMAIN, "xmpp2");

    // The relay: a Toxiproxy container, which joins the network of the federated environment under the name RELAY_HOST.
    // It has a proxy for each server, named after the server's domain, which leads to that server's port 5269. Each
    // server reaches the other through it.
    private static final String RELAY_CONTAINER = "openfire-s2s-relay";
    private static final String RELAY_IMAGE = "ghcr.io/shopify/toxiproxy:2.12.0";
    private static final String RELAY_HOST = "s2s-relay";
    private static final int RELAY_API_PORT = 8474;
    private static final Map<String, Integer> RELAY_PORTS = Map.of(FederatedTestEnvironment.XMPP1_DOMAIN, 5270, FederatedTestEnvironment.XMPP2_DOMAIN, 5269);
    private static final int SERVER_PORT = 5269;
    private static ToxiproxyClient relay;

    // The name of the toxics with which holdRelayed() holds back what the relay relays, and how long they hold it: far
    // longer than any test, so that the data is held until releaseRelayed() removes them.
    private static final String HOLD_TOXIC = "hold";
    private static final Duration HOLD_LATENCY = Duration.ofHours(1);

    /**
     * What the relay drops, on the connections to a server: what the server that opened the connection sends on it, or
     * what the server it leads to sends back, such as acknowledgements.
     */
    public enum RelayDirection {
        TO_RECEIVING_SERVER(ToxicDirection.UPSTREAM),
        TO_SENDING_SERVER(ToxicDirection.DOWNSTREAM);

        private final ToxicDirection toxicDirection;

        RelayDirection(final ToxicDirection toxicDirection) {
            this.toxicDirection = toxicDirection;
        }
    }

    // The name under which earlier versions of these tests copied the overlay that disables server-to-server TLS.
    private static final String LEGACY_OVERLAY_TARGET = "zz-disable-starttls.sql";

    /**
     * The system property that names the directory to which the Openfire logs are exported when the environment
     * stops. Defaults to the working directory.
     */
    public static final String LOG_DIRECTORY_PROPERTY = "openfire.it.log-directory";

    // Time to wait for services to start up completely
    private static final Duration STARTUP_WAIT = Duration.of(3, ChronoUnit.MINUTES);

    // Time for a server that was started again to accept client connections.
    private static final Duration RESTART_WAIT = Duration.ofMinutes(3);

    // Port configuration for each XMPP server
    public static final int XMPP1_PORT = 5221;  // First server client port
    public static final int XMPP2_PORT = 5222;  // Second server client port

    // The admin console (HTTP) of each server, on the host. The administrator is admin / admin.
    public static final int XMPP1_ADMIN_CONSOLE_PORT = 9091;
    public static final int XMPP2_ADMIN_CONSOLE_PORT = 9092;

    // The client port inside a server's container, which the image's health check connects to.
    private static final int CONTAINER_CLIENT_PORT = 5222;

    // Domain names for the federated servers
    public static final String XMPP1_DOMAIN = "xmpp1.localhost.example";
    public static final String XMPP2_DOMAIN = "xmpp2.localhost.example";

    // Pre-configured test users
    // Server 1 users: user1, user2
    // Server 2 users: user3, user4
    public static final String USER_1 = "user1";
    public static final String USER_2 = "user2";
    public static final String USER_3 = "user3";
    public static final String USER_4 = "user4";
    public static final String PASSWORD = "password";

    /**
     * Initializes and starts the federated test environment.
     *
     * This method:
     * 1. Sets up SQL overlay directories with required configuration
     * 2. Launches the Docker containers using docker-compose
     * 3. Waits for services to initialize
     * 4. Registers a shutdown hook for cleanup
     *
     * The method is idempotent - subsequent calls will have no effect
     * if the environment is already initialized.
     *
     * @throws Exception if environment setup fails
     */
    public static synchronized void start() throws Exception {
        if (!initialized) {
            setupSqlOverlay();
            startFederatedEnvironment();
            if (isRelay()) {
                startRelay();
            }
            waitForFederatedEnvironment();
            initialized = true;
            // Register shutdown hook to ensure cleanup happens even if tests fail
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    stop();
                } catch (Exception e) {
                    logger.error("Error during environment cleanup", e);
                }
            }));
            if (isFmuc()) {
                installFmucPlugins();
            }
        }
    }

    /**
     * Stops the federated test environment and performs cleanup.
     *
     * This method:
     * 1. Removes SQL overlay files
     * 2. Stops and removes Docker containers
     * 3. Removes the data directory that the containers wrote to
     *
     * The method is idempotent - subsequent calls will have no effect
     * if the environment is already stopped.
     *
     * @throws Exception if environment cleanup fails
     */
    public static synchronized void stop() throws Exception {
        if (initialized) {
            exportLogs();
            cleanupSqlOverlay();
            removeRelay();
            stopFederatedEnvironment();
            removeDataDirectory();
            initialized = false;
        }
    }

    /**
     * Returns the name of the SQL overlay for the way of authenticating that {@value #S2S_AUTHENTICATION_PROPERTY}
     * selects.
     *
     * @return the file name of the overlay in {@code src/test/resources/docker/federation}
     * @throws IllegalArgumentException if the property has a value other than {@code dialback} or {@code sasl-external}
     */
    static String s2sAuthenticationOverlay() {
        final String mode = System.getProperty(S2S_AUTHENTICATION_PROPERTY, "dialback");
        return switch (mode) {
            case "dialback" -> DIALBACK_OVERLAY;
            case "sasl-external" -> SASL_EXTERNAL_OVERLAY;
            default -> throw new IllegalArgumentException("Unsupported value for " + S2S_AUTHENTICATION_PROPERTY + ": " + mode);
        };
    }

    /**
     * Whether {@value #STREAM_MANAGEMENT_PROPERTY} enables Stream Management on server-to-server connections.
     *
     * @return {@code true} if the property is {@code true}
     */
    static boolean isStreamManagement() {
        return Boolean.parseBoolean(System.getProperty(STREAM_MANAGEMENT_PROPERTY, "false"));
    }

    /**
     * Whether the servers reach each other through the relay: with Stream Management, or when {@value #RELAY_PROPERTY}
     * is {@code true}.
     *
     * @return {@code true} if the server-to-server connections go through the relay
     */
    static boolean isRelay() {
        return isStreamManagement() || Boolean.parseBoolean(System.getProperty(RELAY_PROPERTY, "false"));
    }

    /**
     * Whether {@value #FMUC_PROPERTY} enables FMUC and federates the rooms.
     *
     * @return {@code true} if the property is {@code true}
     */
    static boolean isFmuc() {
        return Boolean.parseBoolean(System.getProperty(FMUC_PROPERTY, "false"));
    }

    /**
     * Sets up SQL overlay directories with configuration files.
     *
     * Copies the script that configures how the servers authenticate to each other: with dialback, which disables
     * server-to-server TLS, or with SASL EXTERNAL, which disables dialback. Removes the overlay under the name that
     * earlier versions of these tests used, so that a file left behind by an interrupted run can't affect either run.
     *
     * @throws IOException if file operations fail
     */
    private static void setupSqlOverlay() throws IOException {
        final String overlay = s2sAuthenticationOverlay();
        logger.info("Setting up SQL overlay directories for server-to-server authentication with {}...", overlay);
        for (int i = 1; i <= 2; i++) {
            Files.createDirectories(Path.of("openfire-docker-compose/federation/sql/" + i));
            Files.deleteIfExists(Path.of("openfire-docker-compose/federation/sql/" + i + "/" + LEGACY_OVERLAY_TARGET));
            Files.copy(
                    Path.of("src/test/resources/docker/federation/" + overlay),
                    Path.of("openfire-docker-compose/federation/sql/" + i + "/" + OVERLAY_TARGET),
                    StandardCopyOption.REPLACE_EXISTING
            );
            final Path streamManagementTarget = Path.of("openfire-docker-compose/federation/sql/" + i + "/" + STREAM_MANAGEMENT_OVERLAY_TARGET);
            if (isStreamManagement()) {
                Files.copy(Path.of("src/test/resources/docker/federation/" + STREAM_MANAGEMENT_OVERLAY), streamManagementTarget, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(streamManagementTarget);
            }
            final Path relayTarget = Path.of("openfire-docker-compose/federation/sql/" + i + "/" + RELAY_OVERLAY_TARGET);
            if (isRelay()) {
                final String otherDomain = i == 1 ? XMPP2_DOMAIN : XMPP1_DOMAIN;
                Files.writeString(relayTarget, relayOverride(otherDomain));
            } else {
                Files.deleteIfExists(relayTarget);
            }
            final Path fmucTarget = Path.of("openfire-docker-compose/federation/sql/" + i + "/" + FMUC_OVERLAY_TARGET);
            if (isFmuc()) {
                Files.copy(Path.of("src/test/resources/docker/federation/" + FMUC_OVERLAY), fmucTarget, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(fmucTarget);
            }
            final Path componentTarget = Path.of("openfire-docker-compose/federation/sql/" + i + "/" + COMPONENT_OVERLAY_TARGET);
            if (isFmuc() && i == 2) {
                Files.writeString(componentTarget, componentOverlay());
            } else {
                Files.deleteIfExists(componentTarget);
            }
        }
    }

    /**
     * The SQL that points a server at the relay for its connections to another domain, and to that domain's conference
     * service, by a DNS override. A DNS override applies to the domain that it names only, and the conference services
     * of the two servers (such as their federated rooms) connect to each other as domains of their own.
     *
     * @param domain the domain that the server connects to
     * @return an SQL statement that sets the DNS override
     */
    private static String relayOverride(final String domain) {
        final String target = RELAY_HOST + ":" + RELAY_PORTS.get(domain);
        String override = "{" + domain + "," + target + "},{" + CONFERENCE_SUBDOMAIN + domain + "," + target + "}";
        if (isFmuc() && XMPP2_DOMAIN.equals(domain)) {
            // The external component that acts as a room on another FMUC node is a domain of the second server's too.
            override += ",{" + FMUC_PEER_COMPONENT_DOMAIN + "," + target + "}";
        }
        return "\n-- Added by FederatedTestEnvironment: this server reaches " + domain + " through the relay.\n"
                + "INSERT INTO ofProperty (name, propValue)\n"
                + "VALUES ('dnsutil.dnsOverride', '" + override + "')\n"
                + "    ON CONFLICT (name) DO UPDATE SET propValue = '" + override + "';\n";
    }

    /**
     * The SQL that makes the second server accept external components (XEP-0114) on its component port, with
     * {@link #FMUC_PEER_COMPONENT_SECRET} as the secret of any component that has no secret of its own. Openfire's default
     * permission policy for components ("blacklist", with nothing blocked) then lets any subdomain connect.
     */
    private static String componentOverlay() {
        return "-- Added by FederatedTestEnvironment: external components, for the FMUC tests' fake FMUC node ("
                + FMUC_PEER_COMPONENT_DOMAIN + ").\n"
                + "INSERT INTO ofProperty (name, propValue)\n"
                + "VALUES ('xmpp.component.socket.active', 'true')\n"
                + "    ON CONFLICT (name) DO UPDATE SET propValue = 'true';\n"
                + "INSERT INTO ofProperty (name, propValue)\n"
                + "VALUES ('xmpp.component.defaultSecret', '" + FMUC_PEER_COMPONENT_SECRET + "')\n"
                + "    ON CONFLICT (name) DO UPDATE SET propValue = '" + FMUC_PEER_COMPONENT_SECRET + "';\n";
    }

    /**
     * Where the test can connect an external component (XEP-0114) to the second server: a port on the host that the
     * relay forwards to the second server's component port. Only when {@value #FMUC_PROPERTY} is {@code true}.
     *
     * @return the host and port to connect to
     * @throws IllegalStateException if the environment does not forward a port to the component port
     */
    public static InetSocketAddress fmucPeerComponentAddress() {
        if (componentAddress == null) {
            throw new IllegalStateException("The environment forwards no port to the component port of the second server; it does so only when " + FMUC_PROPERTY + " is true.");
        }
        return componentAddress;
    }

    /**
     * Installs the plugins in the directory that {@value #FMUC_PLUGIN_DIRECTORY_PROPERTY} names on both running servers,
     * and waits until each server's log reports that it has loaded each of them.
     *
     * The plugins are copied into the containers, rather than into the plugin directory of the federated environment,
     * so that the openfire-docker-compose submodule is left as it is. Openfire finds a new plugin in its plugin
     * directory while it runs, and loads it. Does nothing when the property is not set.
     *
     * @throws IOException if the directory cannot be read, or a docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws IllegalStateException if a server does not load a plugin in time
     */
    private static void installFmucPlugins() throws IOException, InterruptedException {
        final String directory = System.getProperty(FMUC_PLUGIN_DIRECTORY_PROPERTY);
        if (directory == null || directory.isBlank()) {
            return;
        }
        final List<Path> plugins;
        try (Stream<Path> files = Files.list(Path.of(directory))) {
            plugins = files.filter(file -> file.getFileName().toString().endsWith(".jar")).sorted().toList();
        }
        for (final Path plugin : plugins) {
            for (final String service : SERVICES.values()) {
                logger.info("Installing plugin {} on {}...", plugin.getFileName(), service);
                docker(true, "cp", plugin.toAbsolutePath().toString(), container(service) + ":" + CONTAINER_PLUGIN_DIRECTORY + plugin.getFileName());
            }
        }
        final Instant deadline = Instant.now().plus(PLUGIN_LOAD_WAIT);
        for (final Path plugin : plugins) {
            final String name = plugin.getFileName().toString().replaceFirst("\\.jar$", "");
            for (final String service : SERVICES.values()) {
                System.out.print("Waiting for " + service + " to load plugin " + name + "...");
                // The server logs "Successfully loaded plugin 'name'." or "Successfully loaded plugin 'name-version'."
                final String loaded = "Successfully loaded plugin '" + name;
                while (!docker(false, "exec", container(service), "grep", "-c", loaded, CONTAINER_LOG).matches("[1-9][0-9]*")) {
                    if (Instant.now().isAfter(deadline)) {
                        throw new IllegalStateException("Timed out waiting for " + service + " to load plugin " + name);
                    }
                    Thread.sleep(1_000);
                    System.out.print(".");
                }
                System.out.println(" loaded.");
            }
        }
    }

    /**
     * Starts the relay container, through which each server reaches the other ({@link #isRelay()}), on the network of
     * the federated environment, and creates its proxies. A container left behind by an interrupted run is
     * removed first.
     *
     * @throws IOException if the docker command cannot be run, or the relay cannot be configured
     * @throws InterruptedException if the thread is interrupted while waiting for the command
     */
    private static void startRelay() throws IOException, InterruptedException {
        logger.info("Starting the relay container for server-to-server connections...");
        docker(false, "rm", "-f", RELAY_CONTAINER);
        // The network that Docker Compose created for the environment, as the first server's container uses it (the
        // first, should it be on more than one).
        final String network = docker(true, "inspect", "--format",
                "{{range $name, $settings := .NetworkSettings.Networks}}{{$name}} {{end}}", container("xmpp1")).split(" ")[0];
        final List<String> run = new ArrayList<>(List.of("run", "-d", "--name", RELAY_CONTAINER, "--network", network,
                "--network-alias", RELAY_HOST, "-p", "127.0.0.1::" + RELAY_API_PORT));
        if (isFmuc()) {
            run.addAll(List.of("-p", "127.0.0.1::" + COMPONENT_PORT));
        }
        run.add(RELAY_IMAGE);
        docker(true, run.toArray(new String[0]));
        final String api = docker(true, "port", RELAY_CONTAINER, RELAY_API_PORT + "/tcp").lines().findFirst().orElseThrow();
        relay = new ToxiproxyClient(api.substring(0, api.lastIndexOf(':')), Integer.parseInt(api.substring(api.lastIndexOf(':') + 1)));
        final Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (true) {
            try {
                relay.version();
                break;
            } catch (IOException e) {
                if (Instant.now().isAfter(deadline)) {
                    throw e;
                }
                Thread.sleep(200);
            }
        }
        for (final Map.Entry<String, Integer> entry : RELAY_PORTS.entrySet()) {
            relay.createProxy(entry.getKey(), "0.0.0.0:" + entry.getValue(), SERVICES.get(entry.getKey()) + ":" + SERVER_PORT);
        }
        if (isFmuc()) {
            // A port on the host for the fake FMUC node to connect to the second server as an external component.
            relay.createProxy(COMPONENT_PROXY, "0.0.0.0:" + COMPONENT_PORT, SERVICES.get(XMPP2_DOMAIN) + ":" + COMPONENT_PORT);
            final String published = docker(true, "port", RELAY_CONTAINER, COMPONENT_PORT + "/tcp").lines().findFirst().orElseThrow();
            componentAddress = new InetSocketAddress(published.substring(0, published.lastIndexOf(':')),
                    Integer.parseInt(published.substring(published.lastIndexOf(':') + 1)));
        }
    }

    /**
     * Makes the relay drop, from now on, what it relays in one direction on the connections to a server, until
     * {@link #breakRelayedConnections()}.
     *
     * @param receivingDomain the domain of the server that the connections lead to
     * @param direction       the direction in which data is dropped
     * @throws IOException if the relay cannot be configured
     */
    public static void dropRelayed(final String receivingDomain, final RelayDirection direction) throws IOException {
        relay.getProxy(receivingDomain).toxics().timeout("drop-" + direction.name().toLowerCase(), direction.toxicDirection, 0);
    }

    /**
     * Holds back, from now on, everything that the relay relays in both directions on every connection between the
     * servers, without closing any connection, until {@link #releaseRelayed()}: a silent network failure. Nothing gets
     * through, and neither server is told.
     *
     * This uses Toxiproxy's latency toxic (Toxiproxy 2.12.0, toxics/latency.go), with a latency far longer than any test,
     * on both directions of each server's proxy. The relay goes on reading what each server sends, so each server's TCP
     * stack sees its data acknowledged and its writes succeed, and holds the data in order instead of passing it on. A
     * connection that a server opens during the failure is accepted by the relay and connected to the other server, and
     * what either side sends on it is held too. A server that closes a connection during the failure (an orderly close)
     * is seen by the other server only once what was held before it has been passed on.
     *
     * This is how a network outage that TCP rides out looks to the servers: TCP retransmits what is unacknowledged and
     * delivers it, in order, once the network is back, and nothing tells the application in the meantime. What it does
     * not reproduce: TCP giving up on a connection whose data has gone unacknowledged for long enough (about 15 minutes
     * with Linux's defaults), and connection attempts during the failure timing out rather than being accepted.
     *
     * The timeout toxic, which {@link #dropRelayed(String, RelayDirection)} uses, is not suitable here: it discards the
     * data, and removing it closes the connection (TimeoutToxic.Cleanup), so ending the failure would also close every
     * connection between the servers.
     *
     * @throws IOException if the relay cannot be configured
     */
    public static void holdRelayed() throws IOException {
        for (final Proxy proxy : serverToServerProxies()) {
            for (final ToxicDirection direction : ToxicDirection.values()) {
                proxy.toxics().latency(HOLD_TOXIC + "-" + direction.name().toLowerCase(), direction, HOLD_LATENCY.toMillis());
            }
        }
    }

    /**
     * Ends the silent network failure that {@link #holdRelayed()} started: the relay removes the latency toxics, which
     * passes on what it held, at once and in order (Toxiproxy forwards the data that a latency toxic holds when the toxic
     * is removed), and relays as normal from then on. Connections stay open, unless a server closed one during the
     * failure.
     *
     * @throws IOException if the relay cannot be configured
     */
    public static void releaseRelayed() throws IOException {
        for (final Proxy proxy : serverToServerProxies()) {
            for (final var toxic : proxy.toxics().getAll()) {
                if (toxic.getName().startsWith(HOLD_TOXIC)) {
                    toxic.remove();
                }
            }
        }
    }

    /**
     * Breaks every connection through the relay, without closing the streams on them: the relay closes each in an
     * orderly way (TCP FIN) towards both servers, and drops nothing from then on. What was in flight is lost.
     * Connections made later are relayed as normal.
     *
     * A reset connection is not used: Openfire does not keep a session for resumption when its connection is reset
     * (OF-3464).
     *
     * @throws IOException if the relay cannot be configured
     */
    public static void breakRelayedConnections() throws IOException {
        for (final Proxy proxy : serverToServerProxies()) {
            proxy.disable();
            for (final var toxic : proxy.toxics().getAll()) {
                toxic.remove();
            }
            proxy.enable();
        }
    }

    /**
     * Takes the link between the servers down: the relay closes every connection through it, in an orderly way (TCP
     * FIN) towards both servers, and refuses new ones, until {@link #restoreRelay()}. What was in flight is lost.
     *
     * Both servers therefore see their server-to-server connections close at once, and a server that tries to connect
     * to the other during the break is refused at once: the link is down, and both servers can tell.
     *
     * @throws IOException if the relay cannot be configured
     */
    public static void cutRelay() throws IOException {
        for (final Proxy proxy : serverToServerProxies()) {
            proxy.disable();
        }
    }

    /**
     * Brings the link between the servers back up after {@link #cutRelay()}: the relay accepts and relays new
     * connections again, with nothing dropped.
     *
     * @throws IOException if the relay cannot be configured
     */
    public static void restoreRelay() throws IOException {
        for (final Proxy proxy : serverToServerProxies()) {
            for (final var toxic : proxy.toxics().getAll()) {
                toxic.remove();
            }
            proxy.enable();
        }
    }

    /**
     * The relay's proxies for the connections between the servers (one for each server, named after its domain).
     */
    private static List<Proxy> serverToServerProxies() throws IOException {
        final List<Proxy> proxies = new ArrayList<>();
        for (final String domain : RELAY_PORTS.keySet()) {
            proxies.add(relay.getProxy(domain));
        }
        return proxies;
    }

    /**
     * The lines of a running server's Openfire log that contain a text, as they stand now, so that a test can report
     * what the server logged while it ran (by comparing with the lines found before).
     *
     * @param domain the domain of the server
     * @param text   the text to look for (not a pattern)
     * @return the matching lines, in order, each prefixed with its line number and a colon
     * @throws IOException if the docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting for the command
     */
    public static List<String> serverLogLinesContaining(final String domain, final String text) throws IOException, InterruptedException {
        final String output = docker(false, "exec", container(SERVICES.get(domain)), "grep", "-n", "-F", "--", text, CONTAINER_LOG);
        return output.isEmpty() ? List.of() : output.lines().toList();
    }

    private static void removeRelay() throws IOException, InterruptedException {
        componentAddress = null;
        if (isRelay()) {
            docker(false, "rm", "-f", RELAY_CONTAINER);
        }
    }

    /**
     * Stops a server: its container is stopped (Openfire is shut down as on a host shutdown, with a SIGTERM), and
     * keeps its files; the server's database keeps running.
     *
     * @param domain the domain of the server
     * @throws IOException if the docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting for the command
     */
    public static void stopServer(final String domain) throws IOException, InterruptedException {
        logger.info("Stopping the server of {}...", domain);
        docker(true, "stop", container(SERVICES.get(domain)));
    }

    /**
     * Kills a server, as a crash or a power cut would: its container is killed (a SIGKILL, so Openfire does not shut
     * down and sends nothing), and keeps its files; the server's database keeps running. The operating system closes
     * the server's TCP connections as the process ends, so the other server and the relay see them close.
     *
     * @param domain the domain of the server
     * @throws IOException if the docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting for the command
     */
    public static void killServer(final String domain) throws IOException, InterruptedException {
        logger.info("Killing the server of {}...", domain);
        docker(true, "kill", container(SERVICES.get(domain)));
    }

    /**
     * Starts a server that {@link #stopServer(String)} stopped or {@link #killServer(String)} killed, and waits until it accepts client connections, which
     * is what the image's health check tests. The health check itself runs only once a minute, so it is run here
     * directly, every second. Does nothing but wait when the server is already running.
     *
     * @param domain the domain of the server
     * @throws IOException if the docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws IllegalStateException if the server does not accept client connections in time
     */
    public static void startServer(final String domain) throws IOException, InterruptedException {
        final String container = container(SERVICES.get(domain));
        if (!isServerRunning(domain)) {
            logger.info("Starting the server of {}...", domain);
            docker(true, "start", container);
        }
        System.out.print("Waiting for " + container + " to accept client connections...");
        final Instant deadline = Instant.now().plus(RESTART_WAIT);
        while (true) {
            final Process process = new ProcessBuilder("docker", "exec", container, "bash", "-c",
                    "(echo > /dev/tcp/localhost/" + CONTAINER_CLIENT_PORT + ") 2>/dev/null").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            if (process.waitFor() == 0) {
                System.out.println(" accepting.");
                return;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("Timed out waiting for " + container + " to accept client connections");
            }
            Thread.sleep(1_000);
            System.out.print(".");
        }
    }

    /**
     * Whether the container of a server is running.
     *
     * @param domain the domain of the server
     * @return {@code true} if its container is running
     * @throws IOException if the docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting for the command
     */
    public static boolean isServerRunning(final String domain) throws IOException, InterruptedException {
        return "true".equals(docker(false, "inspect", "--format", "{{.State.Running}}", container(SERVICES.get(domain))));
    }

    private static String container(final String service) {
        return COMPOSE_PROJECT + "-" + service + "-1";
    }

    private static String docker(final boolean mustSucceed, final String... args) throws IOException, InterruptedException {
        final String[] command = new String[args.length + 1];
        command[0] = "docker";
        System.arraycopy(args, 0, command, 1, args.length);
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        final String output = new String(process.getInputStream().readAllBytes()).trim();
        final int exitCode = process.waitFor();
        if (mustSucceed && exitCode != 0) {
            throw new IllegalStateException("Command failed (exit code " + exitCode + "): " + String.join(" ", command) + ": " + output);
        }
        return output;
    }

    /**
     * Launches the federated environment using Docker Compose.
     *
     * Executes the start script which:
     * 1. Sets up Docker networks
     * 2. Launches PostgreSQL databases
     * 3. Launches Openfire servers
     * 4. Configures federation between servers
     *
     * @throws IOException if script execution fails
     * @throws InterruptedException if script execution is interrupted
     * @throws RuntimeException if script exits with non-zero status
     */
    private static void startFederatedEnvironment() throws IOException, InterruptedException {
        logger.info("Starting federated environment...");

        File startScript = new File("openfire-docker-compose/federation/start.sh");
        startScript.setExecutable(true);

        ProcessBuilder processBuilder = new ProcessBuilder("/bin/bash", startScript.getPath())
                .directory(new File("."))
                .inheritIO();

        // Set Openfire image name
        // Check environment variable first, fallback to "openfire" if not set
        String openFireImage = System.getenv("OPENFIRE_IMAGE");
        if (openFireImage == null || openFireImage.trim().isEmpty()) {
            openFireImage = "openfire";
        }

        // Set Openfire version tag
        // Check environment variable first, fallback to "latest" if not set
        String openFireTag = System.getenv("OPENFIRE_TAG");
        if (openFireTag == null || openFireTag.trim().isEmpty()) {
            openFireTag = "latest";
        }

        logger.info("Configured to use Openfire Docker image {}:{}", openFireImage, openFireTag);
        processBuilder.environment().put("OPENFIRE_IMAGE", openFireImage);
        processBuilder.environment().put("OPENFIRE_TAG", openFireTag);

        Process process = processBuilder.start();
        int exitCode = process.waitFor();

        if (exitCode != 0) {
            throw new RuntimeException("Failed to start federated environment, exit code: " + exitCode);
        }
    }

    /**
     * Waits for the federated environment to have fully initialized and all servers to be healthy.
     * <p>
     * Blocks until all Openfire instances in the federated environment report a healthy status,
     * or until {@link #STARTUP_WAIT} has elapsed.
     *
     * @throws IllegalStateException if any server does not become healthy within the allotted time
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws IOException if an error occurs communicating with the Docker daemon
     */
    private static void waitForFederatedEnvironment() throws IllegalStateException, InterruptedException, IOException
    {
        logger.info("Waiting up to {} seconds for servers to initialize...", STARTUP_WAIT.toSeconds());
        final Instant deadline = Instant.now().plus(STARTUP_WAIT);
        waitForHealthy(COMPOSE_PROJECT, "xmpp1", deadline);
        waitForHealthy(COMPOSE_PROJECT, "xmpp2", deadline);
    }

    /**
     * Blocks until a specific Docker container reports a healthy status, or the deadline is reached.
     *
     * The container is identified by the standard Compose naming convention: {@code <project>-<service>-1}.
     *
     * Health status is polled using the Docker inspect command.
     *
     * @param project  the Docker Compose project name
     * @param service  the service name within the Compose project
     * @param deadline the point in time after which the wait is abandoned
     * @throws IllegalStateException if the container does not become healthy before the deadline
     * @throws InterruptedException  if the thread is interrupted while waiting
     * @throws IOException           if an error occurs communicating with the Docker daemon
     */
    private static void waitForHealthy(String project, String service, Instant deadline) throws IOException, InterruptedException
    {
        System.out.print("Waiting for " + service + "...");
        while (Instant.now().isBefore(deadline)) {
            if (isContainerHealthy(project, service)) {
                System.out.println(" healthy.");
                return;
            }
            Thread.sleep(1_000);
            System.out.print(".");
        }
        throw new IllegalStateException("Timed out waiting for " + service + " to become healthy");
    }

    /**
     * Checks whether a Docker container is currently reporting a healthy status.
     *
     * Invokes {@code docker inspect} to retrieve the container's health status. Returns {@code false} for any status
     * other than {@code healthy}, including {@code starting}, {@code unhealthy}, or if the container cannot be found.
     *
     * @param project the Docker Compose project name
     * @param service the service name within the Compose project
     * @return {@code true} if the container's health status is {@code healthy}, {@code false} otherwise
     * @throws InterruptedException if the thread is interrupted while waiting for the {@code docker inspect} process to complete
     * @throws IOException if the {@code docker} executable cannot be found or an I/O error occurs
     */
    private static boolean isContainerHealthy(String project, String service) throws IOException, InterruptedException
    {
        final String containerName = project + "-" + service + "-1";
        final ProcessBuilder pb = new ProcessBuilder("docker", "inspect", "--format", "{{.State.Health.Status}}", containerName);
        pb.redirectErrorStream(true);

        final Process process = pb.start();
        final String output = new String(process.getInputStream().readAllBytes()).trim();
        process.waitFor();

        return "healthy".equals(output);
    }

    /**
     * Invokes the get_logs.sh script to export Openfire logs from the images, into the directory that
     * {@value #LOG_DIRECTORY_PROPERTY} names, so that each run's logs are kept next to its test reports.
     *
     * @throws IOException if script execution fails
     * @throws InterruptedException if script execution is interrupted
     */
    private static void exportLogs() throws IOException, InterruptedException {
        final Path logDirectory = Path.of(System.getProperty(LOG_DIRECTORY_PROPERTY, ".")).toAbsolutePath();
        Files.createDirectories(logDirectory);
        logger.info("Exporting Openfire logs to {}...", logDirectory);

        final File script = new File("openfire-docker-compose/scripts/get_logs.sh").getAbsoluteFile();
        script.setExecutable(true);

        // The script writes to relative paths, so it is run from the log directory.
        final ProcessBuilder processBuilder = new ProcessBuilder("/bin/bash", script.getPath())
            .directory(logDirectory.toFile())
            .inheritIO();
        processBuilder.start().waitFor();
    }

    /**
     * Removes SQL overlay files created during setup.
     *
     * @throws IOException if file deletion fails
     */
    private static void cleanupSqlOverlay() throws IOException {
        logger.info("Cleaning up SQL overlay files...");
        for (int i = 1; i <= 2; i++) {
            Files.deleteIfExists(Path.of("openfire-docker-compose/federation/sql/" + i + "/" + OVERLAY_TARGET));
            Files.deleteIfExists(Path.of("openfire-docker-compose/federation/sql/" + i + "/" + STREAM_MANAGEMENT_OVERLAY_TARGET));
            Files.deleteIfExists(Path.of("openfire-docker-compose/federation/sql/" + i + "/" + RELAY_OVERLAY_TARGET));
            Files.deleteIfExists(Path.of("openfire-docker-compose/federation/sql/" + i + "/" + FMUC_OVERLAY_TARGET));
            Files.deleteIfExists(Path.of("openfire-docker-compose/federation/sql/" + i + "/" + COMPONENT_OVERLAY_TARGET));
        }
    }

    /**
     * Stops the federated environment by executing the stop script.
     * This terminates and removes all Docker containers.
     *
     * @throws IOException if script execution fails
     * @throws InterruptedException if script execution is interrupted
     */
    private static void stopFederatedEnvironment() throws IOException, InterruptedException {
        logger.info("Stopping federated environment...");

        File stopScript = new File("openfire-docker-compose/stop.sh");
        stopScript.setExecutable(true);

        ProcessBuilder processBuilder = new ProcessBuilder("/bin/bash", stopScript.getPath())
                .directory(new File("."))
                .inheritIO();

        Process process = processBuilder.start();
        process.waitFor();
    }

    /**
     * Removes the {@code _data} directory of the federated environment, which the Openfire containers write to.
     *
     * On Linux, files that the containers create there are owned by the user that the containers run as, so the user
     * that runs the tests cannot always delete them. The start script deletes this directory, so without this, the
     * environment could not be started again in the same build, as the run with SASL EXTERNAL does after the run with
     * dialback. The directory is therefore deleted from a container, as root.
     *
     * @throws IOException if the docker command cannot be run
     * @throws InterruptedException if the thread is interrupted while waiting for the command
     * @throws IllegalStateException if the directory could not be deleted
     */
    private static void removeDataDirectory() throws IOException, InterruptedException {
        final Path federation = Path.of("openfire-docker-compose/federation").toAbsolutePath();
        if (!Files.exists(federation.resolve("_data"))) {
            return;
        }
        logger.info("Removing the data directory of the federated environment...");
        final ProcessBuilder processBuilder = new ProcessBuilder("docker", "run", "--rm",
                "-v", federation + ":/federation", "alpine:3.20", "rm", "-rf", "/federation/_data")
                .inheritIO();
        final int exitCode = processBuilder.start().waitFor();
        if (exitCode != 0 || Files.exists(federation.resolve("_data"))) {
            throw new IllegalStateException("Failed to remove " + federation.resolve("_data") + ", exit code: " + exitCode);
        }
    }
}
