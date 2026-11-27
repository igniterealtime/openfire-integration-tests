package org.igniterealtime.openfire.integration.federation;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.muc.MultiUserChatManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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

import static org.igniterealtime.openfire.integration.federation.FederatedTestEnvironment.*;

/**
 * Integration tests of messaging in FMUC (XEP-0289, federated MUC): a message that an occupant sends in a room on one
 * server is seen by the occupants of the room that it is federated with on the other server, and a message sent in a
 * room that is not federated stays on its own server.
 *
 * Room muc2 on the first server is federated with room muc4 on the second ({@value FederatedTestEnvironment#FMUC_PROPERTY}
 * enables this). Federation between the rooms starts only when the first occupant joins, so before a message is
 * asserted on, each test waits until a message crosses between the rooms: it sends a probe message until one arrives.
 * Each run of a test sends messages with bodies of its own, so that a message from an earlier test or run, or from the
 * history of the room, cannot satisfy an assertion.
 *
 * The tests assert what an occupant sees, not the FMUC elements that the servers exchange.
 *
 * Runs only when {@value FederatedTestEnvironment#FMUC_PROPERTY} is {@code true}, in the Failsafe execution of the
 * Maven profile {@code fmuc}.
 */
@Tag("fmuc")
public class FmucMessagingIT extends BaseFederationIT {
    private static final Logger logger = LoggerFactory.getLogger(FmucMessagingIT.class);

    // Time for federation between the rooms to be set up, after the occupants have joined.
    private static final Duration FEDERATION_TIMEOUT = Duration.ofSeconds(60);

    // Time between probe messages while waiting for federation to be set up.
    private static final Duration PROBE_INTERVAL = Duration.ofSeconds(2);

    // Time for a message to cross between federated rooms once federation is set up.
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(30);

    // How long an occupant of an unfederated room is watched for a message that must not arrive. A message between
    // federated rooms arrives within a second or two in this environment.
    private static final Duration ABSENCE_WINDOW = Duration.ofSeconds(10);

    private final List<AbstractXMPPConnection> connections = new ArrayList<>();

    // The start of the body of each message that this run of a test sends.
    private String prefix;

    @BeforeEach
    void requireFmuc() {
        Assumptions.assumeTrue(isFmuc(), "FMUC is not enabled for this run");
        prefix = "fmuc-" + UUID.randomUUID() + "-";
    }

    @AfterEach
    void disconnect() {
        for (final AbstractXMPPConnection connection : connections) {
            if (connection.isConnected()) {
                connection.disconnect();
            }
        }
        connections.clear();
    }

    /**
     * A message that a user of the first server sends in muc2 is seen by a user of the second server in muc4.
     */
    @Test
    void messageFromFirstServerIsSeenOnSecondServer() throws Exception {
        final Occupant sender = join(XMPP1_PORT, XMPP1_DOMAIN, USER_1, FEDERATED_ROOM_1);
        final Occupant recipient = join(XMPP2_PORT, XMPP2_DOMAIN, USER_4, FEDERATED_ROOM_2);
        assertMessageSeen(sender, recipient);
    }

    /**
     * A message that a user of the second server sends in muc4 is seen by a user of the first server in muc2, so that
     * each room is tested as the room in which a message is sent and as the room in which it is seen.
     */
    @Test
    void messageFromSecondServerIsSeenOnFirstServer() throws Exception {
        final Occupant recipient = join(XMPP1_PORT, XMPP1_DOMAIN, USER_1, FEDERATED_ROOM_1);
        final Occupant sender = join(XMPP2_PORT, XMPP2_DOMAIN, USER_4, FEDERATED_ROOM_2);
        assertMessageSeen(sender, recipient);
    }

    /**
     * A message that a user of the first server sends in muc1, which is not federated, is not seen by a user of the
     * second server in muc3, which is not federated either.
     */
    @Test
    void messageInUnfederatedRoomIsNotSeenOnOtherServer() throws Exception {
        final Occupant sender = join(XMPP1_PORT, XMPP1_DOMAIN, USER_1, UNFEDERATED_ROOM_1);
        final Occupant recipient = join(XMPP2_PORT, XMPP2_DOMAIN, USER_4, UNFEDERATED_ROOM_2);

        final String body = prefix + "unfederated";
        sender.room.sendMessage(body);

        // The sender sees its own message, so the message was sent and accepted by its room.
        Assertions.assertTrue(sender.awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in " + UNFEDERATED_ROOM_1 + ", so the test could not show anything.");
        Assertions.assertTrue(recipient.awaitBody(body, ABSENCE_WINDOW).isEmpty(),
                "A message sent in " + UNFEDERATED_ROOM_1 + ", which is not federated, was seen in " + UNFEDERATED_ROOM_2 + ".");
    }

    /**
     * Waits until federation between the rooms of the two occupants carries messages from the sender to the recipient,
     * then asserts that a further message from the sender is seen by the recipient, from the sender's nickname.
     */
    private void assertMessageSeen(Occupant sender, Occupant recipient) throws Exception {
        awaitFederation(sender, recipient);

        final String body = prefix + "message";
        sender.room.sendMessage(body);
        final Optional<Message> received = recipient.awaitBody(body, DELIVERY_TIMEOUT);
        Assertions.assertTrue(received.isPresent(),
                "A message sent in " + sender.room.getRoom() + " by " + sender.nickname + " was not seen in "
                + recipient.room.getRoom() + " within " + DELIVERY_TIMEOUT.toSeconds() + " seconds.");
        Assertions.assertEquals(recipient.room.getRoom(), received.get().getFrom().asBareJid(),
                "The message was not seen as a message of the recipient's room.");
        Assertions.assertEquals(sender.nickname, received.get().getFrom().getResourceOrEmpty().toString(),
                "The message was not seen as sent by the sender's nickname.");
    }

    /**
     * Sends probe messages from the sender's room until one is seen in the recipient's room, as federation between the
     * rooms starts only when an occupant joins.
     */
    private void awaitFederation(Occupant sender, Occupant recipient) throws Exception {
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
     * Connects a user to a server and joins a room as that user, with the username as nickname, asking for no history.
     */
    private Occupant join(int port, String domain, String user, String room) throws Exception {
        final XMPPTCPConnectionConfiguration config = XMPPTCPConnectionConfiguration.builder()
                .setHost("localhost")
                .setPort(port)
                .setXmppDomain(domain)
                .setUsernameAndPassword(user, PASSWORD)
                .setSecurityMode(XMPPTCPConnectionConfiguration.SecurityMode.disabled)
                .setConnectTimeout(5000)
                .build();
        final AbstractXMPPConnection connection = new XMPPTCPConnection(config);
        connections.add(connection);
        // A join in a federated room can wait for the other server.
        connection.setReplyTimeout(30_000);
        connection.connect();
        connection.login();

        final MultiUserChat muc = MultiUserChatManager.getInstanceFor(connection).getMultiUserChat(JidCreate.entityBareFrom(room));
        final Occupant occupant = new Occupant(muc, user);
        muc.addMessageListener(occupant.received::add);
        muc.join(muc.getEnterConfigurationBuilder(Resourcepart.from(user)).requestNoHistory().build());
        logger.info("{}@{} joined {}.", user, domain, room);
        return occupant;
    }

    /**
     * A user in a room, and the messages of the room that the user has seen since joining.
     */
    private static final class Occupant {
        final MultiUserChat room;
        final String nickname;
        final List<Message> received = Collections.synchronizedList(new ArrayList<>());

        Occupant(MultiUserChat room, String nickname) {
            this.room = room;
            this.nickname = nickname;
        }

        /**
         * Waits until a message with the given body has been seen, or the timeout passes.
         *
         * @return the message, or empty if it was not seen in time
         */
        Optional<Message> awaitBody(String body, Duration timeout) throws InterruptedException {
            final Instant deadline = Instant.now().plus(timeout);
            while (true) {
                synchronized (received) {
                    for (final Message message : received) {
                        if (body.equals(message.getBody())) {
                            return Optional.of(message);
                        }
                    }
                }
                if (!Instant.now().isBefore(deadline)) {
                    return Optional.empty();
                }
                Thread.sleep(100);
            }
        }
    }
}
