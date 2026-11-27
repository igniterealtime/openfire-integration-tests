package org.igniterealtime.openfire.integration.federation;

import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smackx.muc.MucEnterConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.igniterealtime.openfire.integration.federation.FederatedTestEnvironment.*;

/**
 * Integration tests of how FMUC (XEP-0289, federated MUC) recovers when something interrupts it: the link between the
 * servers goes down and comes back (closed connections that both servers see, or a silent failure in which connections
 * stay open and nothing gets through), a server is restarted (stopped, or killed as in a crash), federation is switched
 * off and on again (on the room, or for the whole server), and a client drops its connection without leaving the room.
 *
 * Each test first puts one user in each federated room and waits until messages cross in both directions
 * ({@link #federate()}). What a test changes is undone after it, whether it passed or not ({@link #restore()}): the
 * link is brought back up, a stopped or killed server is started again, the system properties are set back, and
 * federation of both rooms is switched off and on again in the admin console once their users have left, which clears
 * what each server remembers of the federation, so that a test that leaves the federation broken does not break the
 * tests that follow.
 *
 * Several of these tests fail on Openfire 5.2.0 and earlier, as FMUC is an experimental feature with known defects
 * (OF-2947, OF-2908, OF-2909). Each failure message says what a user expected and what they saw. The tests also log
 * what the users saw while the federation was interrupted, in lines that start with "Observed:", for the record.
 */
@Tag("fmuc")
public class FmucResilienceIT extends BaseFmucIT {
    private static final Logger logger = LoggerFactory.getLogger(FmucResilienceIT.class);

    // The system property that switches FMUC on and off for a whole server.
    private static final String FMUC_ENABLED_PROPERTY = "xmpp.muc.room.fmuc.enabled";

    // Time for messages to cross again after the link is restored, a server is back, or federation is switched on
    // again. Openfire opens a new server-to-server connection when it next has a stanza for the other server, which
    // takes a second or two in this environment, and nothing in FMUC waits for a timer, so a minute allows for several
    // attempts. Probes are sent in both directions throughout, as a busy room would.
    private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);

    // Time between cutting the link and sending during the break, for both servers to see their connections close.
    private static final Duration BREAK_SETTLE = Duration.ofSeconds(3);

    // How long the link stays down after the messages are sent during the break. Each server is refused at once when it
    // tries to connect to the other, so this is ample time for each to try, and fail, to deliver what was sent.
    private static final Duration BREAK_DURATION = Duration.ofSeconds(15);

    // How long the user on the server that stays up is watched, after the other server stops, for the occupants of the
    // other server to leave. A server that is shut down closes its server-to-server connections as it stops.
    private static final Duration SERVER_DOWN_OBSERVATION = Duration.ofSeconds(30);

    // How long the users are watched while federation is switched off.
    private static final Duration SWITCHED_OFF_OBSERVATION = Duration.ofSeconds(10);

    // How many messages of history a user who rejoins after a restart asks for: enough for every message of a test.
    private static final int REJOIN_HISTORY_STANZAS = 50;

    private static final AdminConsole CONSOLE_1 = new AdminConsole(XMPP1_ADMIN_CONSOLE_PORT);
    private static final AdminConsole CONSOLE_2 = new AdminConsole(XMPP2_ADMIN_CONSOLE_PORT);

    /**
     * One side of the federation: a server, its federated room and the room that it joins (if any), the user who joins
     * it, a second user of the same server, and the server's admin console.
     */
    private record Side(String description, int port, String domain, String room, String outboundPeer,
                        String user, String otherUser, AdminConsole console) {
        String where() {
            return room.substring(0, room.indexOf('@')) + " on " + description;
        }
    }

    private static final Side FIRST = new Side("the first server", XMPP1_PORT, XMPP1_DOMAIN, FEDERATED_ROOM_1, FEDERATED_ROOM_2, USER_1, USER_2, CONSOLE_1);
    private static final Side SECOND = new Side("the second server", XMPP2_PORT, XMPP2_DOMAIN, FEDERATED_ROOM_2, null, USER_4, USER_3, CONSOLE_2);

    /**
     * One user in each federated room, with federation between the rooms carrying messages in both directions.
     */
    private record Federated(Occupant first, Occupant second) {
        Occupant on(Side side) {
            return side == FIRST ? first : second;
        }
    }

    /**
     * Whether probes sent in each direction were seen on the other side, and how long after the first probe the first
     * one to be seen was sent (null if none was seen), to within the interval between probes.
     */
    private record Crossing(boolean firstToSecond, boolean secondToFirst, Duration firstToSecondAfter, Duration secondToFirstAfter) {
        boolean both() {
            return firstToSecond && secondToFirst;
        }
    }

    /**
     * A silent network failure between the servers: how long it lasts, and the setting of the server-to-server idle
     * timeout ({@value #SERVER_IDLE_PROPERTY}) during the test, or null to leave Openfire's default (30 minutes).
     *
     * Nothing in Openfire detects a dead server-to-server connection sooner than that idle timeout. Openfire sends no
     * keep-alive on server-to-server connections: the XMPP ping that NettyIdleStateKeepAliveHandler sends to an idle
     * connection is for client connections only. Netty's IdleStateHandler, set up with half the idle timeout when a
     * connection is opened (NettyServerInitializer, NettySessionInitializer), marks a connection that has read nothing
     * for that long, and NettyIdleStateKeepAliveHandler closes it when it is still silent at the next event; each
     * server's ServerCleanupTask (LocalSessionManager for incoming sessions, RoutingTableImpl for outgoing ones) also
     * closes sessions inactive for longer than the timeout, every three minutes. TCP keep-alive (on, with the operating
     * system's default of two hours before the first probe) is answered by the relay, as a real network's routers would
     * not, and is far longer anyway. RemoteServerManager's socket timeout (xmpp.server.read.timeout, two minutes)
     * applies only while dialback is negotiated.
     *
     * SHORT is far shorter than the default idle timeout. LONG is longer than an idle timeout lowered to one minute for
     * the test, as a failure longer than 30 minutes cannot be part of the test run: with it, Openfire closes the silent
     * connections during the failure, as it would after 30 minutes with its default setting.
     */
    private enum SilentOutage {
        SHORT(Duration.ofSeconds(20), null),
        LONG(Duration.ofSeconds(120), Duration.ofSeconds(60));

        private final Duration length;
        private final Duration idleTimeout;

        SilentOutage(Duration length, Duration idleTimeout) {
            this.length = length;
            this.idleTimeout = idleTimeout;
        }

        String describe() {
            return "a silent network failure of " + length.toSeconds() + " seconds between the servers (connections left open, nothing "
                    + "getting through)" + (idleTimeout == null ? "" : ", with the server-to-server idle timeout lowered to "
                    + idleTimeout.toSeconds() + " seconds");
        }
    }

    /**
     * What happened during a silent network failure: the message sent on each side during it, and what each user saw
     * at its end, just before it ended.
     */
    private record SilentFailure(String fromFirst, String fromSecond, boolean firstSeesSecond, boolean secondSeesFirst,
                                 int firstErrors, int secondErrors, boolean fromFirstArrivedDuring, boolean fromSecondArrivedDuring) {
    }

    // The system property that sets how long a server-to-server connection may stay silent before Openfire closes it.
    private static final String SERVER_IDLE_PROPERTY = "xmpp.server.session.idle";

    // Openfire's default for SERVER_IDLE_PROPERTY, in milliseconds, which a test that lowers it sets back.
    private static final long DEFAULT_SERVER_IDLE_MILLIS = Duration.ofMinutes(30).toMillis();

    // What a test changed, for restore() to undo.
    private boolean relayCut;
    private boolean relayHeld;
    private boolean serverIdleTimeoutLowered;
    private final Set<Side> propertySwitchedOff = new HashSet<>();

    // --- The link between the servers goes down and comes back (OF-2947) -----------------------------------------

    /**
     * After the link between the servers has been down, with a message sent on each side during the break, and is
     * restored, a new message sent in either room is seen in the other.
     */
    @Test
    void newMessagesCrossAfterLinkBetweenServersIsRestored() throws Exception {
        // Arrange
        final Federated federated = federate();

        // Act
        breakLinkAndSendOnEachSide(federated);
        final Crossing crossing = awaitCrossing(federated.first(), federated.second(), RECOVERY_TIMEOUT);

        // Assert
        Assertions.assertAll(
                () -> Assertions.assertTrue(crossing.firstToSecond(), "After the link between the servers was down for "
                        + (BREAK_SETTLE.plus(BREAK_DURATION)).toSeconds() + " seconds and was restored, a user in "
                        + SECOND.where() + " expected to see new messages that " + federated.first().nickname + " sent in "
                        + FIRST.where() + ", but saw none of those sent over " + RECOVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(crossing.secondToFirst(), "After the link between the servers was down for "
                        + (BREAK_SETTLE.plus(BREAK_DURATION)).toSeconds() + " seconds and was restored, a user in "
                        + FIRST.where() + " expected to see new messages that " + federated.second().nickname + " sent in "
                        + SECOND.where() + ", but saw none of those sent over " + RECOVERY_TIMEOUT.toSeconds() + " seconds."));
    }

    /**
     * A message sent in either room while the link between the servers is down is seen in the other room once the
     * link is restored.
     */
    @Test
    void messagesSentWhileLinkWasDownArriveOnceItIsRestored() throws Exception {
        // Arrange
        final Federated federated = federate();

        // Act
        final List<String> sentDuringBreak = breakLinkAndSendOnEachSide(federated);
        final Crossing crossing = awaitCrossing(federated.first(), federated.second(), RECOVERY_TIMEOUT);
        final boolean firstMessageArrived = federated.second().awaitBody(sentDuringBreak.get(0), ABSENCE_WINDOW).isPresent();
        final boolean secondMessageArrived = federated.first().awaitBody(sentDuringBreak.get(1), ABSENCE_WINDOW).isPresent();

        // Assert
        final String newMessages = crossing.both() ? "New messages crossed in both directions after the link was restored."
                : "New messages did not cross in both directions either after the link was restored (" + describe(crossing) + ").";
        Assertions.assertAll(
                () -> Assertions.assertTrue(firstMessageArrived, "A user in " + SECOND.where() + " expected to see the message that "
                        + federated.first().nickname + " sent in " + FIRST.where() + " while the link between the servers was down, "
                        + "once the link was restored, but did not see it within " + RECOVERY_TIMEOUT.plus(ABSENCE_WINDOW).toSeconds()
                        + " seconds. " + newMessages),
                () -> Assertions.assertTrue(secondMessageArrived, "A user in " + FIRST.where() + " expected to see the message that "
                        + federated.second().nickname + " sent in " + SECOND.where() + " while the link between the servers was down, "
                        + "once the link was restored, but did not see it within " + RECOVERY_TIMEOUT.plus(ABSENCE_WINDOW).toSeconds()
                        + " seconds. " + newMessages));
    }

    /**
     * Takes the link between the servers down, sends a message in each room during the break, and brings the link
     * back up.
     *
     * @return the body of the message sent in the first server's room, then that of the message sent in the second's
     */
    private List<String> breakLinkAndSendOnEachSide(Federated federated) throws Exception {
        logger.info("Taking the link between the servers down.");
        cutRelay();
        relayCut = true;
        Thread.sleep(BREAK_SETTLE.toMillis());

        final String fromFirst = prefix + "sent-during-break-on-" + FIRST.domain();
        final String fromSecond = prefix + "sent-during-break-on-" + SECOND.domain();
        federated.first().room.sendMessage(fromFirst);
        federated.second().room.sendMessage(fromSecond);
        Assertions.assertTrue(federated.first().awaitBody(fromFirst, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in " + FIRST.where() + " during the break, so the test could not show anything.");
        Assertions.assertTrue(federated.second().awaitBody(fromSecond, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in " + SECOND.where() + " during the break, so the test could not show anything.");
        Thread.sleep(BREAK_DURATION.toMillis());

        logger.info("Observed: during the break, {} saw the occupants {} and {} saw {}; error messages received: {} and {}.",
                federated.first().nickname, federated.first().describeOccupants(),
                federated.second().nickname, federated.second().describeOccupants(),
                federated.first().errors.size(), federated.second().errors.size());
        logger.info("Restoring the link between the servers.");
        restoreRelay();
        relayCut = false;
        return List.of(fromFirst, fromSecond);
    }

    // --- A silent network failure: connections stay open, nothing gets through (OF-2947) ---------------------------

    /**
     * After a silent network failure of 20 seconds between the servers, with a message sent on each side during it, a
     * new message sent in either room is seen in the other. The failure is the relay holding back everything it
     * relays, without closing any connection (FederatedTestEnvironment.holdRelayed), as during a network outage that TCP
     * rides out. The time it took is logged ("Observed: after ... probe round(s)").
     */
    @Test
    void newMessagesCrossAfterShortSilentNetworkFailure() throws Exception {
        assertNewMessagesCrossAfterSilentFailure(SilentOutage.SHORT);
    }

    /**
     * As {@link #newMessagesCrossAfterShortSilentNetworkFailure()}, with a failure of 120 seconds and the
     * server-to-server idle timeout lowered to 60 seconds, so that Openfire closes the silent connections during the
     * failure.
     */
    @Test
    void newMessagesCrossAfterLongSilentNetworkFailure() throws Exception {
        assertNewMessagesCrossAfterSilentFailure(SilentOutage.LONG);
    }

    /**
     * A message sent in either room during a silent network failure of 20 seconds is seen in the other room once the
     * failure ends. The relay passes on what it held when the failure ends, over the connections on which it was sent,
     * which are still open: what TCP does after an outage that it rides out.
     */
    @Test
    void messagesSentDuringShortSilentNetworkFailureArrive() throws Exception {
        assertMessagesSentDuringSilentFailureArrive(SilentOutage.SHORT);
    }

    /**
     * As {@link #messagesSentDuringShortSilentNetworkFailureArrive()}, with a failure of 120 seconds and the
     * server-to-server idle timeout lowered to 60 seconds, so that Openfire closes the silent connections during the
     * failure.
     */
    @Test
    void messagesSentDuringLongSilentNetworkFailureArrive() throws Exception {
        assertMessagesSentDuringSilentFailureArrive(SilentOutage.LONG);
    }

    /**
     * During a silent network failure of 20 seconds, each user still sees the other in the room and is shown no error:
     * nothing has been refused, and what they send is delivered once the network is back
     * ({@link #messagesSentDuringShortSilentNetworkFailureArrive()}). What each user saw is observed at the end of the
     * failure, just before it ends.
     */
    @Test
    void usersSeeNoChangeDuringShortSilentNetworkFailure() throws Exception {
        assertUsersSeeNoChangeDuringSilentFailure(SilentOutage.SHORT);
    }

    /**
     * As {@link #usersSeeNoChangeDuringShortSilentNetworkFailure()}, with a failure of 120 seconds and the
     * server-to-server idle timeout lowered to 60 seconds, so that Openfire closes the silent connections during the
     * failure.
     */
    @Test
    void usersSeeNoChangeDuringLongSilentNetworkFailure() throws Exception {
        assertUsersSeeNoChangeDuringSilentFailure(SilentOutage.LONG);
    }

    private void assertNewMessagesCrossAfterSilentFailure(SilentOutage outage) throws Exception {
        // Arrange
        final Federated federated = federate(outage);

        // Act
        silentNetworkFailure(federated, outage);
        final Crossing crossing = awaitCrossing(federated.first(), federated.second(), RECOVERY_TIMEOUT);

        // Assert
        final String context = "After " + outage.describe() + " ended, ";
        Assertions.assertAll(
                () -> Assertions.assertTrue(crossing.firstToSecond(), context + "a user in " + SECOND.where() + " expected to see new "
                        + "messages that " + federated.first().nickname + " sent in " + FIRST.where() + ", but saw none of those sent over "
                        + RECOVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(crossing.secondToFirst(), context + "a user in " + FIRST.where() + " expected to see new "
                        + "messages that " + federated.second().nickname + " sent in " + SECOND.where() + ", but saw none of those sent over "
                        + RECOVERY_TIMEOUT.toSeconds() + " seconds."));
    }

    private void assertMessagesSentDuringSilentFailureArrive(SilentOutage outage) throws Exception {
        // Arrange
        final Federated federated = federate(outage);

        // Act
        final SilentFailure failure = silentNetworkFailure(federated, outage);
        final Crossing crossing = awaitCrossing(federated.first(), federated.second(), RECOVERY_TIMEOUT);
        final boolean firstMessageArrived = federated.second().awaitBody(failure.fromFirst(), ABSENCE_WINDOW).isPresent();
        final boolean secondMessageArrived = federated.first().awaitBody(failure.fromSecond(), ABSENCE_WINDOW).isPresent();

        // Assert
        final String newMessages = crossing.both() ? "New messages crossed in both directions after the failure ended."
                : "New messages did not cross in both directions either after the failure ended (" + describe(crossing) + ").";
        Assertions.assertAll(
                () -> Assertions.assertTrue(firstMessageArrived, "A user in " + SECOND.where() + " expected to see the message that "
                        + federated.first().nickname + " sent in " + FIRST.where() + " during " + outage.describe()
                        + ", once it ended, but did not see it within " + RECOVERY_TIMEOUT.plus(ABSENCE_WINDOW).toSeconds()
                        + " seconds. " + newMessages),
                () -> Assertions.assertTrue(secondMessageArrived, "A user in " + FIRST.where() + " expected to see the message that "
                        + federated.second().nickname + " sent in " + SECOND.where() + " during " + outage.describe()
                        + ", once it ended, but did not see it within " + RECOVERY_TIMEOUT.plus(ABSENCE_WINDOW).toSeconds()
                        + " seconds. " + newMessages));
    }

    private void assertUsersSeeNoChangeDuringSilentFailure(SilentOutage outage) throws Exception {
        // Arrange
        final Federated federated = federate(outage);

        // Act
        final SilentFailure failure = silentNetworkFailure(federated, outage);

        // Assert
        final String context = "At the end of " + outage.describe() + ", ";
        Assertions.assertAll(
                () -> Assertions.assertTrue(failure.firstSeesSecond(), context + federated.first().nickname + " in " + FIRST.where()
                        + " expected still to see " + federated.second().nickname + " in the room, but no longer did."),
                () -> Assertions.assertTrue(failure.secondSeesFirst(), context + federated.second().nickname + " in " + SECOND.where()
                        + " expected still to see " + federated.first().nickname + " in the room, but no longer did."),
                () -> Assertions.assertEquals(0, failure.firstErrors(), context + federated.first().nickname + " in " + FIRST.where()
                        + " expected no error from the room, as nothing was refused, but received " + failure.firstErrors() + "."),
                () -> Assertions.assertEquals(0, failure.secondErrors(), context + federated.second().nickname + " in " + SECOND.where()
                        + " expected no error from the room, as nothing was refused, but received " + failure.secondErrors() + "."));
    }

    /**
     * As {@link #federate()}, with the server-to-server idle timeout first set as the outage asks. A lowered idle
     * timeout applies only to connections opened after it is set, so the connections between the servers are closed
     * first, and federation then opens new ones.
     */
    private Federated federate(SilentOutage outage) throws Exception {
        if (outage.idleTimeout != null) {
            serverIdleTimeoutLowered = true;
            for (final Side side : List.of(FIRST, SECOND)) {
                side.console().setSystemProperty(SERVER_IDLE_PROPERTY, Long.toString(outage.idleTimeout.toMillis()));
            }
            breakRelayedConnections();
        }
        return federate();
    }

    /**
     * Starts a silent network failure between the servers, sends a message in each room straight away, waits until the
     * failure has lasted as long as the outage says, records what each user sees, and ends the failure.
     */
    private SilentFailure silentNetworkFailure(Federated federated, SilentOutage outage) throws Exception {
        final int firstErrorsBefore = federated.first().errors.size();
        final int secondErrorsBefore = federated.second().errors.size();
        logger.info("Starting {}.", outage.describe());
        holdRelayed();
        relayHeld = true;
        final Instant start = Instant.now();

        final String fromFirst = prefix + "sent-during-silent-failure-on-" + FIRST.domain();
        final String fromSecond = prefix + "sent-during-silent-failure-on-" + SECOND.domain();
        federated.first().room.sendMessage(fromFirst);
        federated.second().room.sendMessage(fromSecond);
        Assertions.assertTrue(federated.first().awaitBody(fromFirst, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in " + FIRST.where() + " during the failure, so the test could not show anything.");
        Assertions.assertTrue(federated.second().awaitBody(fromSecond, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in " + SECOND.where() + " during the failure, so the test could not show anything.");
        final Duration remaining = Duration.between(Instant.now(), start.plus(outage.length));
        if (!remaining.isNegative()) {
            Thread.sleep(remaining.toMillis());
        }

        final SilentFailure failure = new SilentFailure(fromFirst, fromSecond,
                federated.first().seesOccupant(federated.second().nickname),
                federated.second().seesOccupant(federated.first().nickname),
                federated.first().errors.size() - firstErrorsBefore,
                federated.second().errors.size() - secondErrorsBefore,
                hasBody(federated.second(), fromFirst), hasBody(federated.first(), fromSecond));
        logger.info("Observed: at the end of {}: {} saw the occupants {} and {} saw {}; error messages received during it: {} and {}; "
                        + "messages sent during it already seen on the other side: {} and {}.",
                outage.describe(), federated.first().nickname, federated.first().describeOccupants(),
                federated.second().nickname, federated.second().describeOccupants(), failure.firstErrors(), failure.secondErrors(),
                failure.fromFirstArrivedDuring(), failure.fromSecondArrivedDuring());
        logger.info("Ending the silent network failure.");
        releaseRelayed();
        relayHeld = false;
        return failure;
    }

    // --- A server is restarted (OF-2908) -------------------------------------------------------------------------

    /**
     * The first server, whose room muc2 joins muc4 on the second server, is stopped and started again, while a user of
     * the second server stays in muc4 and sends a message. The user of the first server reconnects and rejoins.
     */
    @Test
    void roomRecoversAfterJoiningServerRestarts() throws Exception {
        assertRecoversAfterRestart(FIRST, SECOND, Shutdown.GRACEFUL);
    }

    /**
     * The second server, whose room muc4 is joined by muc2 on the first server, is stopped and started again, while a
     * user of the first server stays in muc2 and sends a message. The user of the second server reconnects and
     * rejoins.
     */
    @Test
    void roomRecoversAfterJoinedServerRestarts() throws Exception {
        assertRecoversAfterRestart(SECOND, FIRST, Shutdown.GRACEFUL);
    }

    /**
     * As {@link #roomRecoversAfterJoiningServerRestarts()}, with the first server killed (a crash: Openfire does not
     * shut down) rather than stopped.
     */
    @Test
    void roomRecoversAfterJoiningServerCrashes() throws Exception {
        assertRecoversAfterRestart(FIRST, SECOND, Shutdown.CRASH);
    }

    /**
     * As {@link #roomRecoversAfterJoinedServerRestarts()}, with the second server killed (a crash: Openfire does not
     * shut down) rather than stopped.
     */
    @Test
    void roomRecoversAfterJoinedServerCrashes() throws Exception {
        assertRecoversAfterRestart(SECOND, FIRST, Shutdown.CRASH);
    }

    /**
     * How a server goes down before it is started again: stopped, so that Openfire shuts down as on a host shutdown, or
     * killed, as in a crash, so that Openfire does nothing more.
     */
    private enum Shutdown {
        GRACEFUL("was restarted", "stopped"),
        CRASH("crashed and was started again", "crashed");

        private final String restarted;
        private final String down;

        Shutdown(String restarted, String down) {
            this.restarted = restarted;
            this.down = down;
        }

        void apply(Side side) throws Exception {
            if (this == GRACEFUL) {
                stopServer(side.domain());
            } else {
                killServer(side.domain());
            }
        }
    }

    private void assertRecoversAfterRestart(Side restartedSide, Side survivingSide, Shutdown shutdown) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant survivor = federated.on(survivingSide);
        final Occupant leaving = federated.on(restartedSide);

        // Act: the server goes down, and the user who stays up sends a message.
        shutdown.apply(restartedSide);
        final boolean remoteOccupantLeft = survivor.awaitOccupant(leaving.nickname, false, SERVER_DOWN_OBSERVATION);
        logger.info("Observed: after {} {}, {} in {} {} {} leave within {} seconds; occupants seen: {}.",
                restartedSide.description(), shutdown.down, survivor.nickname, survivingSide.where(),
                remoteOccupantLeft ? "saw" : "did not see", leaving.nickname, SERVER_DOWN_OBSERVATION.toSeconds(),
                survivor.describeOccupants());

        final String sentWhileDown = prefix + "sent-while-" + restartedSide.domain() + "-was-down";
        survivor.room.sendMessage(sentWhileDown);
        final boolean survivorSawOwnMessage = survivor.awaitBody(sentWhileDown, DELIVERY_TIMEOUT).isPresent();

        // Act: the server comes back, and its user reconnects and rejoins, asking for history. The presences that the
        // user who stayed up receives from now on show whether they see the other user come back, whether or not they
        // saw them leave.
        final int presencesBeforeRejoin = survivor.presences.size();
        startServer(restartedSide.domain());
        final Occupant rejoined = join(restartedSide.port(), restartedSide.domain(), restartedSide.user(), PASSWORD,
                restartedSide.room(), leaving.nickname, enter -> enter.requestMaxStanzasHistory(REJOIN_HISTORY_STANZAS));
        final Crossing crossing = awaitCrossing(restartedSide == FIRST ? rejoined : survivor, restartedSide == FIRST ? survivor : rejoined, RECOVERY_TIMEOUT);
        final boolean missedMessageArrived = rejoined.awaitBody(sentWhileDown, ABSENCE_WINDOW).isPresent();
        final boolean survivorSeesRejoined = await(() -> {
            synchronized (survivor.presences) {
                return survivor.presences.subList(presencesBeforeRejoin, survivor.presences.size()).stream()
                        .anyMatch(presence -> presence.isAvailable()
                                && leaving.nickname.equals(presence.getFrom().getResourceOrEmpty().toString()));
            }
        }, ABSENCE_WINDOW) && survivor.seesOccupant(leaving.nickname);
        logger.info("Observed: after {} {}, {} saw the occupants {} and {} saw {}.", restartedSide.description(), shutdown.restarted,
                rejoined.nickname, rejoined.describeOccupants(), survivor.nickname, survivor.describeOccupants());

        // Assert
        final boolean fromRestarted = restartedSide == FIRST ? crossing.firstToSecond() : crossing.secondToFirst();
        final boolean toRestarted = restartedSide == FIRST ? crossing.secondToFirst() : crossing.firstToSecond();
        final String context = "After " + restartedSide.description() + " " + shutdown.restarted + " and " + rejoined.nickname
                + " reconnected and rejoined " + restartedSide.where() + ", ";
        Assertions.assertAll(
                () -> Assertions.assertTrue(fromRestarted, context + "a user in " + survivingSide.where()
                        + " expected to see new messages that " + rejoined.nickname + " sent, but saw none of those sent over "
                        + RECOVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(toRestarted, context + rejoined.nickname + " expected to see new messages that "
                        + survivor.nickname + " sent in " + survivingSide.where() + ", but saw none of those sent over "
                        + RECOVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(missedMessageArrived, context + rejoined.nickname + " expected to see the message that "
                        + survivor.nickname + " sent in " + survivingSide.where() + " while " + restartedSide.description()
                        + " was down (in the room's history or otherwise), but did not."),
                () -> Assertions.assertTrue(survivorSawOwnMessage, survivor.nickname + " sent a message in " + survivingSide.where()
                        + " while " + restartedSide.description() + " was down, and expected the room to show it, but it did not."),
                () -> Assertions.assertTrue(survivorSeesRejoined, context + survivor.nickname + " in " + survivingSide.where()
                        + " expected to see " + rejoined.nickname + " come back (a new presence of theirs in the room), but did not"
                        + (remoteOccupantLeft ? "." : "; nor had they seen them leave when " + restartedSide.description() + " " + shutdown.down + ".")
                        + " The occupants they saw: " + survivor.describeOccupants() + "."));
    }

    // --- Federation is switched off and on again (OF-2909) -------------------------------------------------------

    /**
     * Federation of muc2 on the first server is switched off and on again on the room's Federation page in the admin
     * console, while a user is in each room. The users stay in their rooms, and messages cross again.
     */
    @Test
    void roomsReconnectAfterRoomFederationIsSwitchedOffAndOnOnFirstServer() throws Exception {
        assertReconnectAfterSwitchingOffAndOn(FIRST, false);
    }

    /**
     * As {@link #roomsReconnectAfterRoomFederationIsSwitchedOffAndOnOnFirstServer()}, for muc4 on the second server.
     */
    @Test
    void roomsReconnectAfterRoomFederationIsSwitchedOffAndOnOnSecondServer() throws Exception {
        assertReconnectAfterSwitchingOffAndOn(SECOND, false);
    }

    /**
     * FMUC is switched off and on again for the whole of the first server, with the system property
     * {@value #FMUC_ENABLED_PROPERTY}, while a user is in each room. The users stay in their rooms, and messages cross
     * again.
     */
    @Test
    void roomsReconnectAfterFmucIsSwitchedOffAndOnOnFirstServer() throws Exception {
        assertReconnectAfterSwitchingOffAndOn(FIRST, true);
    }

    /**
     * As {@link #roomsReconnectAfterFmucIsSwitchedOffAndOnOnFirstServer()}, on the second server.
     */
    @Test
    void roomsReconnectAfterFmucIsSwitchedOffAndOnOnSecondServer() throws Exception {
        assertReconnectAfterSwitchingOffAndOn(SECOND, true);
    }

    private void assertReconnectAfterSwitchingOffAndOn(Side switchedSide, boolean wholeServer) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Side otherSide = switchedSide == FIRST ? SECOND : FIRST;
        final Occupant local = federated.on(switchedSide);
        final Occupant remote = federated.on(otherSide);
        final String what = wholeServer
                ? "FMUC was switched off and on again for " + switchedSide.description() + " (system property " + FMUC_ENABLED_PROPERTY + ")"
                : "federation of " + switchedSide.where() + " was switched off and on again on the room's Federation page";

        // Act: switch off, and watch what the users see.
        if (wholeServer) {
            propertySwitchedOff.add(switchedSide);
            switchedSide.console().setSystemProperty(FMUC_ENABLED_PROPERTY, "false");
        } else {
            switchedSide.console().setRoomFederation(switchedSide.room(), false, switchedSide.outboundPeer());
        }
        final boolean localSawRemoteLeave = local.awaitOccupant(remote.nickname, false, SWITCHED_OFF_OBSERVATION);
        final boolean remoteSawLocalLeave = remote.awaitOccupant(local.nickname, false, Duration.ZERO);
        logger.info("Observed: while switched off ({}): {} in {} {} still joined, {} {} leave, occupants {}; {} in {} {} still joined, {} {} leave, occupants {}.",
                what, local.nickname, switchedSide.where(), local.room.isJoined() ? "was" : "was not",
                localSawRemoteLeave ? "saw" : "did not see", remote.nickname, local.describeOccupants(),
                remote.nickname, otherSide.where(), remote.room.isJoined() ? "was" : "was not",
                remoteSawLocalLeave ? "saw" : "did not see", local.nickname, remote.describeOccupants());

        // Act: switch on again.
        if (wholeServer) {
            switchedSide.console().setSystemProperty(FMUC_ENABLED_PROPERTY, "true");
            propertySwitchedOff.remove(switchedSide);
        } else {
            switchedSide.console().setRoomFederation(switchedSide.room(), true, switchedSide.outboundPeer());
        }
        final Crossing crossing = awaitCrossing(federated.first(), federated.second(), RECOVERY_TIMEOUT);
        final boolean localSeesRemote = local.awaitOccupant(remote.nickname, true, ABSENCE_WINDOW);
        final boolean remoteSeesLocal = remote.awaitOccupant(local.nickname, true, Duration.ZERO);
        logger.info("Observed: after switching on again ({}): {} saw the occupants {} and {} saw {}.", what,
                local.nickname, local.describeOccupants(), remote.nickname, remote.describeOccupants());

        // Assert
        final String context = "After " + what + ", with " + federated.first().nickname + " in " + FIRST.where()
                + " and " + federated.second().nickname + " in " + SECOND.where() + " throughout, ";
        Assertions.assertAll(
                () -> Assertions.assertTrue(crossing.firstToSecond(), context + federated.second().nickname
                        + " expected to see new messages that " + federated.first().nickname + " sent, but saw none of those sent over "
                        + RECOVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(crossing.secondToFirst(), context + federated.first().nickname
                        + " expected to see new messages that " + federated.second().nickname + " sent, but saw none of those sent over "
                        + RECOVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(localSeesRemote, context + local.nickname + " expected to see " + remote.nickname
                        + " among the occupants again, but did not. The occupants they saw: " + local.describeOccupants() + "."),
                () -> Assertions.assertTrue(remoteSeesLocal, context + remote.nickname + " expected to see " + local.nickname
                        + " among the occupants again, but did not. The occupants they saw: " + remote.describeOccupants() + "."));
    }

    // --- A client drops its connection without leaving ------------------------------------------------------------

    /**
     * A user of the first server whose client drops its connection without leaving muc2 (no unavailable presence) is
     * seen leaving by a user in muc4 on the second server.
     */
    @Test
    void droppedClientOnFirstServerIsSeenLeavingOnSecondServer() throws Exception {
        assertDroppedClientSeenLeaving(FIRST, SECOND);
    }

    /**
     * As {@link #droppedClientOnFirstServerIsSeenLeavingOnSecondServer()}, from the second server to the first.
     */
    @Test
    void droppedClientOnSecondServerIsSeenLeavingOnFirstServer() throws Exception {
        assertDroppedClientSeenLeaving(SECOND, FIRST);
    }

    private void assertDroppedClientSeenLeaving(Side dropSide, Side observerSide) throws Exception {
        // Arrange: the user who drops joins without Stream Management, so that the server ends their session when the
        // connection closes, rather than keeping it for the client to resume. A second user in the same room, on the
        // same server, shows that the server noticed.
        final Federated federated = federate();
        final Occupant remoteObserver = federated.on(observerSide);
        final Occupant dropper = join(dropSide.port(), dropSide.domain(), dropSide.otherUser(), PASSWORD, dropSide.room(),
                dropSide.otherUser() + "-dropping-" + shortId(), MucEnterConfiguration.Builder::requestNoHistory, false);
        final Occupant localObserver = federated.on(dropSide);
        Assertions.assertTrue(remoteObserver.awaitOccupant(dropper.nickname, true, DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " did not see " + dropper.nickname + " join " + dropSide.where()
                + ", so the test could not show whether they see them leave.");
        Assertions.assertTrue(localObserver.awaitOccupant(dropper.nickname, true, DELIVERY_TIMEOUT),
                "A user in " + dropSide.where() + " did not see " + dropper.nickname + " in the room, so the test could not show anything.");

        // Act: the socket is closed without a presence of type unavailable or the closing of the stream.
        ((XMPPTCPConnection) dropper.connection).instantShutdown();

        // Assert
        Assertions.assertTrue(localObserver.awaitOccupant(dropper.nickname, false, DELIVERY_TIMEOUT),
                "A user in " + dropSide.where() + " did not see " + dropper.nickname + " leave within " + DELIVERY_TIMEOUT.toSeconds()
                + " seconds of their client dropping its connection, so the test could not show what the other server sees.");
        Assertions.assertTrue(remoteObserver.awaitOccupant(dropper.nickname, false, DELIVERY_TIMEOUT),
                "The client of " + dropper.nickname + " in " + dropSide.where() + " dropped its connection without leaving the room, "
                + "and users on " + dropSide.description() + " saw them leave; a user in " + observerSide.where()
                + " expected to see them leave too, but still saw them in the room " + DELIVERY_TIMEOUT.toSeconds()
                + " seconds later. The occupants they saw: " + remoteObserver.describeOccupants() + ".");
    }

    // --- Helpers ------------------------------------------------------------------------------------------------

    /**
     * Puts one user in each federated room, with nicknames of this run's own, and waits until messages cross in both
     * directions.
     */
    private Federated federate() throws Exception {
        final String id = shortId();
        final Occupant first = join(FIRST.port(), FIRST.domain(), FIRST.user(), PASSWORD, FIRST.room(), FIRST.user() + "-" + id,
                MucEnterConfiguration.Builder::requestNoHistory);
        final Occupant second = join(SECOND.port(), SECOND.domain(), SECOND.user(), PASSWORD, SECOND.room(), SECOND.user() + "-" + id,
                MucEnterConfiguration.Builder::requestNoHistory);
        awaitFederation(first, second);
        awaitFederation(second, first);
        return new Federated(first, second);
    }

    /**
     * Sends a probe message from each user every {@link #PROBE_INTERVAL}, until a probe from each has been seen by the
     * other, or the timeout passes.
     *
     * @param first  the user in the first server's room
     * @param second the user in the second server's room
     */
    private Crossing awaitCrossing(Occupant first, Occupant second, Duration timeout) throws Exception {
        final List<String> fromFirst = new ArrayList<>();
        final List<String> fromSecond = new ArrayList<>();
        final List<Instant> sentAt = new ArrayList<>();
        final Instant start = Instant.now();
        final Instant deadline = start.plus(timeout);
        Duration firstToSecondAfter = null;
        Duration secondToFirstAfter = null;
        int probes = 0;
        while (true) {
            probes++;
            sentAt.add(Instant.now());
            if (firstToSecondAfter == null) {
                fromFirst.add(prefix + "recovery-probe-" + probes + "-from-" + FIRST.domain());
                send(first, fromFirst.get(fromFirst.size() - 1));
            }
            if (secondToFirstAfter == null) {
                fromSecond.add(prefix + "recovery-probe-" + probes + "-from-" + SECOND.domain());
                send(second, fromSecond.get(fromSecond.size() - 1));
            }
            Thread.sleep(PROBE_INTERVAL.toMillis());
            if (firstToSecondAfter == null) {
                firstToSecondAfter = firstSeen(fromFirst, second, sentAt, start);
            }
            if (secondToFirstAfter == null) {
                secondToFirstAfter = firstSeen(fromSecond, first, sentAt, start);
            }
            if ((firstToSecondAfter != null && secondToFirstAfter != null) || !Instant.now().isBefore(deadline)) {
                break;
            }
        }
        final Crossing crossing = new Crossing(firstToSecondAfter != null, secondToFirstAfter != null, firstToSecondAfter, secondToFirstAfter);
        logger.info("Observed: after {} probe round(s), {}; the first probe seen from {} was sent {} s after the first probe, the first seen from {} {} s after it.",
                probes, describe(crossing), FIRST.where(), crossing.firstToSecondAfter() == null ? "-" : crossing.firstToSecondAfter().toSeconds(),
                SECOND.where(), crossing.secondToFirstAfter() == null ? "-" : crossing.secondToFirstAfter().toSeconds());
        return crossing;
    }

    /**
     * The time after the first probe round at which the earliest of the probes that the recipient has seen was sent, or
     * null if it has seen none. Probes are sent one per round, so the n-th probe in the list was sent in the n-th round.
     */
    private static Duration firstSeen(List<String> probes, Occupant recipient, List<Instant> sentAt, Instant start) {
        for (int i = 0; i < probes.size(); i++) {
            if (hasBody(recipient, probes.get(i))) {
                return Duration.between(start, sentAt.get(i));
            }
        }
        return null;
    }

    private static void send(Occupant sender, String body) {
        try {
            sender.room.sendMessage(body);
        } catch (Exception e) {
            // A user whose connection is gone cannot send; the probe is simply not seen.
            logger.warn("{} could not send {}: {}", sender.nickname, body, e.toString());
        }
    }

    private static boolean hasBody(Occupant occupant, String body) {
        synchronized (occupant.received) {
            return occupant.received.stream().anyMatch(message -> body.equals(message.getBody()));
        }
    }

    private static String describe(Crossing crossing) {
        return "messages from " + FIRST.where() + " to " + SECOND.where() + (crossing.firstToSecond() ? " crossed" : " did not cross")
                + ", from " + SECOND.where() + " to " + FIRST.where() + (crossing.secondToFirst() ? " crossed" : " did not cross");
    }

    private String shortId() {
        return prefix.substring("fmuc-".length(), "fmuc-".length() + 8);
    }

    /**
     * Undoes what the test changed, whether it passed or not, so that the tests that follow find the environment as
     * this test found it. The users leave first. Federation of both rooms is then switched off and on again, which
     * clears what each server remembers of it (such as a federation that the other server no longer knows of after a
     * restart, or occupants that never left).
     */
    @AfterEach
    void restore() throws Exception {
        if (!isFmuc()) {
            return;
        }
        final List<Exception> problems = new ArrayList<>();
        attempt(problems, () -> {
            if (relayCut) {
                restoreRelay();
                relayCut = false;
            }
        });
        attempt(problems, () -> {
            if (relayHeld) {
                releaseRelayed();
                relayHeld = false;
            }
        });
        for (final Side side : List.of(FIRST, SECOND)) {
            attempt(problems, () -> startServer(side.domain()));
        }
        attempt(problems, this::leaveAndDisconnect);
        if (serverIdleTimeoutLowered) {
            // The connections opened while the idle timeout was lowered keep it, so they are closed too.
            for (final Side side : List.of(FIRST, SECOND)) {
                attempt(problems, () -> side.console().setSystemProperty(SERVER_IDLE_PROPERTY, Long.toString(DEFAULT_SERVER_IDLE_MILLIS)));
            }
            attempt(problems, FederatedTestEnvironment::breakRelayedConnections);
            serverIdleTimeoutLowered = false;
        }
        for (final Side side : List.copyOf(propertySwitchedOff)) {
            attempt(problems, () -> {
                side.console().setSystemProperty(FMUC_ENABLED_PROPERTY, "true");
                propertySwitchedOff.remove(side);
            });
        }
        // The joining room first, so that it does not process the joined room's notice that the federation ended.
        for (final Side side : List.of(FIRST, SECOND)) {
            attempt(problems, () -> side.console().setRoomFederation(side.room(), false, side.outboundPeer()));
        }
        for (final Side side : List.of(SECOND, FIRST)) {
            attempt(problems, () -> side.console().setRoomFederation(side.room(), true, side.outboundPeer()));
        }
        if (!problems.isEmpty()) {
            final IllegalStateException failure = new IllegalStateException("Could not restore the environment after the test.");
            problems.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private static void attempt(List<Exception> problems, Step step) {
        try {
            step.run();
        } catch (Exception e) {
            logger.error("A step of restoring the environment failed.", e);
            problems.add(e);
        }
    }
}
