package org.igniterealtime.openfire.integration.federation;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.filter.AndFilter;
import org.jivesoftware.smack.filter.FromMatchesFilter;
import org.jivesoftware.smack.filter.StanzaTypeFilter;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;
import org.jivesoftware.smackx.muc.MucEnterConfiguration;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.muc.MultiUserChatManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.jxmpp.jid.EntityBareJid;
import org.jxmpp.jid.EntityFullJid;
import org.jxmpp.jid.impl.JidCreate;
import org.jxmpp.jid.parts.Resourcepart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.igniterealtime.openfire.integration.federation.FederatedTestEnvironment.*;

/**
 * Base class for integration tests of FMUC (XEP-0289, federated MUC): users who join the federated rooms on either
 * server, and a wait for federation between the rooms to carry messages.
 *
 * Room muc2 on the first server is federated with room muc4 on the second ({@value FederatedTestEnvironment#FMUC_PROPERTY}
 * enables this). Federation between the rooms starts only when the first occupant joins muc2, so a test that needs
 * federation to be in place waits until a message crosses between the rooms ({@link #awaitFederation}).
 *
 * The rooms, their subject and their history persist from one test to the next within a run, so each run of a test
 * uses text of its own ({@link #prefix}) for message bodies, status texts and subjects, so that something left by an
 * earlier test, or by the history of a room, cannot satisfy an assertion. After each test, every user leaves the rooms
 * that they joined before disconnecting, so that each test starts with no occupants in the federated rooms.
 *
 * Tests skip themselves unless {@value FederatedTestEnvironment#FMUC_PROPERTY} is {@code true}, which the Failsafe
 * execution of the Maven profile {@code fmuc} sets.
 */
public abstract class BaseFmucIT extends BaseFederationIT {
    private static final Logger logger = LoggerFactory.getLogger(BaseFmucIT.class);

    // Time for federation between the rooms to be set up, after the occupants have joined.
    protected static final Duration FEDERATION_TIMEOUT = Duration.ofSeconds(60);

    // Time between probe messages while waiting for federation to be set up.
    protected static final Duration PROBE_INTERVAL = Duration.ofSeconds(2);

    // Time for a stanza to cross between federated rooms once federation is set up.
    protected static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(30);

    // How long an occupant is watched for something that must not arrive. A message between federated rooms arrives
    // within a second or two in this environment.
    protected static final Duration ABSENCE_WINDOW = Duration.ofSeconds(10);

    // Time for the servers to process the leaves at the end of a test (and for the joined room to tell the joining room
    // that it has left the federation, when no occupants are left), before the next test joins.
    private static final Duration SETTLE_AFTER_LEAVING = Duration.ofSeconds(2);

    // The administrator of each server, who owns the rooms of that server in the seed data (and so is a moderator in them).
    protected static final String ADMIN = "admin";
    protected static final String ADMIN_PASSWORD = "admin";

    private final List<AbstractXMPPConnection> connections = new ArrayList<>();
    private final List<Occupant> occupants = new ArrayList<>();

    /**
     * The start of the text (message bodies, status texts, subjects) that this run of a test sends; unique per run.
     */
    protected String prefix;

    @BeforeEach
    void requireFmuc() {
        Assumptions.assumeTrue(isFmuc(), "FMUC is not enabled for this run");
        prefix = "fmuc-" + UUID.randomUUID() + "-";
    }

    /**
     * Every user leaves the rooms that they joined, and disconnects. Does nothing more when called again, so that a
     * subclass can call it before it restores what a test changed.
     */
    @AfterEach
    void leaveAndDisconnect() throws InterruptedException {
        boolean left = false;
        for (final Occupant occupant : occupants) {
            if (occupant.connection.isConnected() && occupant.room.isJoined()) {
                try {
                    occupant.room.leave();
                    left = true;
                } catch (Exception e) {
                    logger.warn("{} could not leave {}.", occupant.nickname, occupant.room.getRoom(), e);
                }
            }
        }
        occupants.clear();
        if (left) {
            Thread.sleep(SETTLE_AFTER_LEAVING.toMillis());
        }
        for (final AbstractXMPPConnection connection : connections) {
            if (connection.isConnected()) {
                connection.disconnect();
            }
        }
        connections.clear();
    }

    /**
     * Connects a user to a server and joins a room as that user, with the username as nickname, asking for no history.
     */
    protected Occupant join(int port, String domain, String user, String room) throws Exception {
        return join(port, domain, user, PASSWORD, room, user, MucEnterConfiguration.Builder::requestNoHistory);
    }

    /**
     * Connects a user to a server and joins a room as that user.
     *
     * Everything that the user receives from the room (presences, messages, subject changes) is recorded from before
     * the join, so that the presences and history that the room sends on joining are recorded too.
     *
     * @param enter changes to the request to join (for example, the history to ask for, or the presence to join with)
     */
    protected Occupant join(int port, String domain, String user, String password, String room, String nickname,
                            Consumer<MucEnterConfiguration.Builder> enter) throws Exception {
        return join(port, domain, user, password, room, nickname, enter, true);
    }

    /**
     * As {@link #join(int, String, String, String, String, String, Consumer)}, with or without Stream Management
     * (XEP-0198) on the client's connection. Smack uses it with resumption when the server offers it, and Openfire then
     * keeps the session of a client whose connection breaks, for the client to resume, so the user stays in the room.
     *
     * @param streamManagement whether the client uses Stream Management
     */
    protected Occupant join(int port, String domain, String user, String password, String room, String nickname,
                            Consumer<MucEnterConfiguration.Builder> enter, boolean streamManagement) throws Exception {
        final AbstractXMPPConnection connection = connect(port, domain, user, password, streamManagement);

        final EntityBareJid roomJid = JidCreate.entityBareFrom(room);
        final MultiUserChat muc = MultiUserChatManager.getInstanceFor(connection).getMultiUserChat(roomJid);
        final Occupant occupant = new Occupant(connection, muc, nickname);
        occupants.add(occupant);

        // Every presence from the room, as the client receives it, in order (including those of occupants that leave).
        connection.addStanzaListener(stanza -> {
            occupant.presences.add((Presence) stanza);
            logger.info("{} in {} received presence: {}", nickname, room, stanza.toXML());
        }, new AndFilter(StanzaTypeFilter.PRESENCE, FromMatchesFilter.create(roomJid)));
        // Error messages from the room or its occupants, which the room's message listener does not see.
        connection.addStanzaListener(stanza -> {
            occupant.errors.add((Message) stanza);
            logger.info("{} in {} received an error message: {}", nickname, room, stanza.toXML());
        }, new AndFilter(StanzaTypeFilter.MESSAGE, FromMatchesFilter.create(roomJid),
                stanza -> ((Message) stanza).getType() == Message.Type.error));
        muc.addMessageListener(message -> {
            occupant.received.add(message);
            logger.info("{} in {} received message: {}", nickname, room, message.toXML());
        });
        muc.addSubjectUpdatedListener((subject, from) -> occupant.subjects.add(subject));

        final MucEnterConfiguration.Builder builder = muc.getEnterConfigurationBuilder(Resourcepart.from(nickname));
        enter.accept(builder);
        muc.join(builder.build());
        logger.info("{}@{} joined {} as {}.", user, domain, room, nickname);
        return occupant;
    }

    /**
     * Connects a user to a server and logs in, without joining a room. The connection is closed after the test.
     */
    protected AbstractXMPPConnection connect(int port, String domain, String user, String password) throws Exception {
        return connect(port, domain, user, password, true);
    }

    private AbstractXMPPConnection connect(int port, String domain, String user, String password, boolean streamManagement) throws Exception {
        final XMPPTCPConnectionConfiguration config = XMPPTCPConnectionConfiguration.builder()
                .setHost("localhost")
                .setPort(port)
                .setXmppDomain(domain)
                .setUsernameAndPassword(user, password)
                .setSecurityMode(XMPPTCPConnectionConfiguration.SecurityMode.disabled)
                .setConnectTimeout(5000)
                .build();
        final XMPPTCPConnection connection = new XMPPTCPConnection(config);
        connection.setUseStreamManagement(streamManagement);
        connections.add(connection);
        // A join in a federated room can wait for the other server.
        connection.setReplyTimeout(30_000);
        connection.connect();
        connection.login();
        return connection;
    }

    /**
     * Sends probe messages from the sender's room until one is seen in the recipient's room, as federation between the
     * rooms starts only when an occupant joins.
     */
    protected void awaitFederation(Occupant sender, Occupant recipient) throws Exception {
        final Instant deadline = Instant.now().plus(FEDERATION_TIMEOUT);
        int probes = 0;
        while (Instant.now().isBefore(deadline)) {
            final String probe = prefix + "probe-" + (++probes);
            sender.room.sendMessage(probe);
            if (recipient.awaitBody(probe, PROBE_INTERVAL).isPresent()) {
                logger.info("Federation from {} to {} carried probe {} of {}.", sender.room.getRoom(), recipient.room.getRoom(), probes, probes);
                return;
            }
        }
        Assertions.fail("No message sent in " + sender.room.getRoom() + " was seen in " + recipient.room.getRoom()
                + " within " + FEDERATION_TIMEOUT.toSeconds() + " seconds of both occupants joining (" + probes + " probes sent).");
    }

    /**
     * Waits until a condition holds, checking it every 100 ms, or the timeout passes.
     *
     * @return whether the condition held in time
     */
    protected static boolean await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        final Instant deadline = Instant.now().plus(timeout);
        while (true) {
            if (condition.getAsBoolean()) {
                return true;
            }
            if (!Instant.now().isBefore(deadline)) {
                return false;
            }
            Thread.sleep(100);
        }
    }

    /**
     * A user in a room, and what the user has received from the room since just before joining.
     */
    protected static final class Occupant {
        final AbstractXMPPConnection connection;
        final MultiUserChat room;
        final String nickname;
        final List<Message> received = Collections.synchronizedList(new ArrayList<>());
        final List<Presence> presences = Collections.synchronizedList(new ArrayList<>());
        final List<String> subjects = Collections.synchronizedList(new ArrayList<>());
        final List<Message> errors = Collections.synchronizedList(new ArrayList<>());

        Occupant(AbstractXMPPConnection connection, MultiUserChat room, String nickname) {
            this.connection = connection;
            this.room = room;
            this.nickname = nickname;
        }

        /**
         * Waits until a message with the given body has been seen, or the timeout passes.
         *
         * @return the message, or empty if it was not seen in time
         */
        Optional<Message> awaitBody(String body, Duration timeout) throws InterruptedException {
            final AtomicReference<Message> found = new AtomicReference<>();
            await(() -> {
                synchronized (received) {
                    received.stream().filter(message -> body.equals(message.getBody())).findFirst().ifPresent(found::set);
                }
                return found.get() != null;
            }, timeout);
            return Optional.ofNullable(found.get());
        }

        /**
         * The address of an occupant of this user's room, by nickname.
         */
        EntityFullJid occupantAddress(String nickname) throws Exception {
            return JidCreate.entityFullFrom(room.getRoom(), Resourcepart.from(nickname));
        }

        /**
         * Whether this user sees an occupant with the given nickname in the room (the room's occupant list as the
         * user's client holds it).
         */
        boolean seesOccupant(String nickname) throws Exception {
            return room.getOccupants().contains(occupantAddress(nickname));
        }

        /**
         * Waits until this user sees, or no longer sees, an occupant with the given nickname in the room.
         *
         * @return whether that happened in time
         */
        boolean awaitOccupant(String nickname, boolean present, Duration timeout) throws Exception {
            final EntityFullJid address = occupantAddress(nickname);
            return await(() -> room.getOccupants().contains(address) == present, timeout);
        }

        /**
         * Waits until the latest presence that this user's client holds for an occupant matches a condition.
         *
         * @return whether that happened in time
         */
        boolean awaitOccupantPresence(String nickname, Predicate<Presence> condition, Duration timeout) throws Exception {
            final EntityFullJid address = occupantAddress(nickname);
            return await(() -> {
                final Presence presence = room.getOccupantPresence(address);
                return presence != null && condition.test(presence);
            }, timeout);
        }

        /**
         * Waits until the subject of the room, as this user's client holds it, is the given subject.
         *
         * @return whether that happened in time
         */
        boolean awaitSubject(String subject, Duration timeout) throws InterruptedException {
            return await(() -> subject.equals(room.getSubject()), timeout);
        }

        /**
         * The nicknames of the occupants that this user sees in the room, for failure messages.
         */
        String describeOccupants() {
            return room.getOccupants().stream()
                    .map(address -> address.getResourceOrEmpty().toString())
                    .sorted()
                    .collect(Collectors.joining(", ", "[", "]"));
        }

        /**
         * The presences that this user received from an occupant, as mode and status, for failure messages.
         */
        String describePresencesOf(String nickname) {
            synchronized (presences) {
                return presences.stream()
                        .filter(presence -> nickname.equals(presence.getFrom().getResourceOrEmpty().toString()))
                        .map(presence -> presence.getType() + (presence.getType() == Presence.Type.available
                                ? "/" + presence.getMode() + (presence.getStatus() != null ? " '" + presence.getStatus() + "'" : "")
                                : ""))
                        .collect(Collectors.joining(", ", "[", "]"));
            }
        }

        /**
         * The subjects that this user received from the room, in order, for failure messages.
         */
        String describeSubjects() {
            synchronized (subjects) {
                return subjects.stream().map(subject -> "'" + subject + "'").collect(Collectors.joining(", ", "[", "]"));
            }
        }
    }
}
