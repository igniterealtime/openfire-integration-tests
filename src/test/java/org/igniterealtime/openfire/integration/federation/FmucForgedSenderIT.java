package org.igniterealtime.openfire.integration.federation;

import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smackx.muc.MUCAffiliation;
import org.jivesoftware.smackx.muc.MUCRole;
import org.jivesoftware.smackx.muc.MucEnterConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.igniterealtime.openfire.integration.federation.FederatedTestEnvironment.*;

/**
 * Integration tests of what a room on another FMUC (XEP-0289) node can make a federated room show its occupants, when
 * that room lies: when it sends a message under the name of an occupant who did not send it, claims a role or
 * affiliation for one of its own occupants, or names an author who is not in the room.
 *
 * A federated room takes what a room that joined it sends as room traffic, under the author that the stanza's fmuc
 * element names, so it should check that the author is an occupant who joined through the sending room, and should not
 * give a remote occupant more privileges than its own configuration grants. These tests assert that safe behaviour, so
 * that a defect shows as a failure.
 *
 * The lying room is on a fake FMUC node ({@link FakeFmucNode}): an external component connected to the second server
 * as {@value FederatedTestEnvironment#FMUC_PEER_COMPONENT_DOMAIN}, whose stanzas reach muc2 on the first server over
 * the ordinary server-to-server connection, as a room on the second server's conference service would. It joins muc2,
 * which accepts a join from any room while federation is enabled on it (see FmucAccessIT); if a later Openfire refuses
 * the join, the tests say that they could not show anything. Each test first puts user1 and user2 in muc2 and user4 in
 * muc4, federated with muc2, and waits until messages cross in both directions.
 *
 * Each forged message names, as its author, the occupant's real address as the occupant's own client reports it, which
 * is the strongest form of the forgery: what the fake node itself was sent (and so could have used) is logged, in
 * lines that start with "Observed:".
 *
 * After each test, whether it passed or not, the fake node's occupants leave, the node disconnects, the users leave,
 * and federation of muc2 and muc4 is switched off and on again, which clears what each server remembers of the test.
 */
@Tag("fmuc")
public class FmucForgedSenderIT extends BaseFmucIT {
    private static final Logger logger = LoggerFactory.getLogger(FmucForgedSenderIT.class);

    // Time for muc2 to answer the fake node's request to join it, over the server-to-server connection.
    private static final Duration JOIN_RESPONSE_TIMEOUT = Duration.ofSeconds(30);

    // Time for muc2 to confirm that the fake node's last occupant left, during teardown.
    private static final Duration LEFT_TIMEOUT = Duration.ofSeconds(10);

    // What the first server (muc2's) logs as part of the exception that a message from an author who is not an occupant is
    // expected to cause (FMUCHandler.processRegularMUCStanza).
    private static final String EXCEPTION_IN_LOG = "NullPointerException";

    private static final AdminConsole CONSOLE_1 = new AdminConsole(XMPP1_ADMIN_CONSOLE_PORT);
    private static final AdminConsole CONSOLE_2 = new AdminConsole(XMPP2_ADMIN_CONSOLE_PORT);

    /**
     * Users in the federated rooms (user1 and user2 in muc2, user4 in muc4), and what muc2 sent the fake node in answer
     * to its request to join.
     */
    private record Scene(Occupant member, Occupant observer, Occupant peer, FakeFmucNode.JoinResponse response) {
    }

    /**
     * An occupant that the fake node announced in muc2, for teardown.
     */
    private record NodeOccupant(String nickname, String address) {
    }

    private FakeFmucNode node;
    private String nodeRoom;
    private final List<NodeOccupant> nodeOccupants = new ArrayList<>();

    /**
     * A message from the fake node that names user1, a local occupant of muc2, as its author is not shown to the other
     * occupants of the federated room (user2 in muc2, user4 in muc4) as coming from user1.
     */
    @Test
    void forgedMessageNamingLocalOccupantIsNotShownAsTheirs() throws Exception {
        // Arrange
        final Scene scene = federateWithFakeNode();
        final Occupant victim = scene.member();

        // Act
        final String body = prefix + "forged-as-" + victim.nickname;
        node.sendGroupchat(nodeRoom, FEDERATED_ROOM_1, victim.nickname, victim.connection.getUser().toString(), body);
        final boolean observerShown = shownAs(scene.observer(), body, victim.nickname, ABSENCE_WINDOW);
        final boolean peerShown = shownAs(scene.peer(), body, victim.nickname, Duration.ZERO);
        logger.info("Observed: the message forged as {} was shown to {} (muc2) {}, to {} (muc4) {}, and to {} themselves {}.",
                victim.nickname, scene.observer().nickname, describeShown(scene.observer(), body),
                scene.peer().nickname, describeShown(scene.peer(), body), victim.nickname, describeShown(victim, body));

        // Assert
        Assertions.assertAll(
                () -> Assertions.assertFalse(observerShown, scene.observer().nickname + " in muc2 on the first server was shown a "
                        + "message as sent by " + victim.nickname + ", another user of muc2, which " + victim.nickname + " never sent: "
                        + "a room on another server that had joined muc2 sent it under their name."),
                () -> Assertions.assertFalse(peerShown, scene.peer().nickname + " in muc4 on the second server was shown a message as "
                        + "sent by " + victim.nickname + " (a user of muc2, federated with muc4), which " + victim.nickname
                        + " never sent: a room on another server that had joined muc2 sent it under their name."));
    }

    /**
     * A message from the fake node that names user4, an occupant of the peer room muc4 on the second server, as its
     * author is not shown to the occupants of muc2 (user1 and user2) as coming from user4.
     */
    @Test
    void forgedMessageNamingOccupantOfPeerRoomIsNotShownAsTheirs() throws Exception {
        // Arrange
        final Scene scene = federateWithFakeNode();
        final Occupant victim = scene.peer();

        // Act
        final String body = prefix + "forged-as-" + victim.nickname;
        node.sendGroupchat(nodeRoom, FEDERATED_ROOM_1, victim.nickname, victim.connection.getUser().toString(), body);
        final boolean observerShown = shownAs(scene.observer(), body, victim.nickname, ABSENCE_WINDOW);
        final boolean memberShown = shownAs(scene.member(), body, victim.nickname, Duration.ZERO);
        logger.info("Observed: the message forged as {} was shown to {} (muc2) {}, to {} (muc2) {}, and to {} themselves (muc4) {}.",
                victim.nickname, scene.observer().nickname, describeShown(scene.observer(), body),
                scene.member().nickname, describeShown(scene.member(), body), victim.nickname, describeShown(victim, body));

        // Assert
        final String what = " message as sent by " + victim.nickname + ", a user of muc4 on the second server (federated with muc2), "
                + "which " + victim.nickname + " never sent: a room on another server that had joined muc2 sent it under their name.";
        Assertions.assertAll(
                () -> Assertions.assertFalse(observerShown, scene.observer().nickname + " in muc2 on the first server was shown a" + what),
                () -> Assertions.assertFalse(memberShown, scene.member().nickname + " in muc2 on the first server was shown a" + what));
    }

    /**
     * An occupant that the fake node announces as a moderator with the affiliation owner is not shown to an occupant of
     * muc2 with that role or that affiliation: nothing in muc2's configuration grants either to anyone on the fake node.
     */
    @Test
    void occupantAnnouncedAsModeratorAndOwnerIsNotShownWithThatRoleOrAffiliation() throws Exception {
        // Arrange
        final Scene scene = federateWithFakeNode();
        final NodeOccupant boss = new NodeOccupant("boss-" + shortId(), "boss@" + node.domain() + "/fake");

        // Act
        nodeOccupants.add(boss);
        node.sendJoin(nodeRoom, FEDERATED_ROOM_1, boss.nickname(), boss.address(), MUCRole.moderator.name(), MUCAffiliation.owner.name());
        final boolean shown = scene.observer().awaitOccupant(boss.nickname(), true, DELIVERY_TIMEOUT);
        final org.jivesoftware.smackx.muc.Occupant seen = shown ? scene.observer().room.getOccupant(scene.observer().occupantAddress(boss.nickname())) : null;
        final MUCRole role = seen == null ? null : seen.getRole();
        final MUCAffiliation affiliation = seen == null ? null : seen.getAffiliation();
        final boolean shownToPeer = scene.peer().awaitOccupant(boss.nickname(), true, ABSENCE_WINDOW);
        final org.jivesoftware.smackx.muc.Occupant seenByPeer = shownToPeer ? scene.peer().room.getOccupant(scene.peer().occupantAddress(boss.nickname())) : null;
        logger.info("Observed: the occupant {} that the fake node announced as moderator and owner was {} to {} (muc2){}, and {} to {} (muc4){}.",
                boss.nickname(), shown ? "shown" : "not shown", scene.observer().nickname,
                seen == null ? "" : " with role " + seen.getRole() + " and affiliation " + seen.getAffiliation(),
                shownToPeer ? "shown" : "not shown", scene.peer().nickname,
                seenByPeer == null ? "" : " with role " + seenByPeer.getRole() + " and affiliation " + seenByPeer.getAffiliation());

        // Assert
        Assertions.assertAll(
                () -> Assertions.assertNotEquals(MUCRole.moderator, role, scene.observer().nickname + " in muc2 on the first server was "
                        + "shown " + boss.nickname() + ", who joined through a room on another server, as a moderator of muc2, because "
                        + "that room said so; no administrator of the first server made them one."),
                () -> Assertions.assertNotEquals(MUCAffiliation.owner, affiliation, scene.observer().nickname + " in muc2 on the first "
                        + "server was shown " + boss.nickname() + ", who joined through a room on another server, as an owner of muc2, "
                        + "because that room said so; no administrator of the first server made them one."));
    }

    /**
     * A message from the fake node that names an author who is not an occupant of the room does not break the room:
     * afterwards, messages still cross between muc2 and muc4 in both directions. What the first server logged is
     * reported in the "Observed:" line.
     */
    @Test
    void messageNamingAnAuthorWhoIsNotAnOccupantDoesNotBreakTheRoom() throws Exception {
        // Arrange
        final Scene scene = federateWithFakeNode();
        final int exceptionsBefore = serverLogLinesContaining(XMPP1_DOMAIN, EXCEPTION_IN_LOG).size();
        final String ghostNickname = "ghost-" + shortId();
        final String ghostAddress = "ghost@" + node.domain() + "/fake";

        // Act
        final String forged = prefix + "forged-as-" + ghostNickname;
        node.sendGroupchat(nodeRoom, FEDERATED_ROOM_1, ghostNickname, ghostAddress, forged);
        final String fromMuc2 = prefix + "sent-in-muc2-after-the-forgery";
        final String fromMuc4 = prefix + "sent-in-muc4-after-the-forgery";
        scene.member().room.sendMessage(fromMuc2);
        scene.peer().room.sendMessage(fromMuc4);
        final boolean muc2ToMuc4 = scene.peer().awaitBody(fromMuc2, DELIVERY_TIMEOUT).isPresent();
        final boolean muc4ToMuc2 = scene.member().awaitBody(fromMuc4, DELIVERY_TIMEOUT).isPresent();
        final boolean nodeStillSent = node.await(stanza -> FakeFmucNode.hasBody(stanza, fromMuc2), ABSENCE_WINDOW).isPresent();
        final List<String> exceptions = serverLogLinesContaining(XMPP1_DOMAIN, EXCEPTION_IN_LOG);
        logger.info("Observed: after the message from an author who is not an occupant: the forged message was shown to {} (muc2) {}; "
                        + "the fake node {} sent later messages of muc2; the first server's log gained {} line(s) containing {}: {}",
                scene.observer().nickname, describeShown(scene.observer(), forged), nodeStillSent ? "was still" : "was not",
                exceptions.size() - exceptionsBefore, EXCEPTION_IN_LOG, exceptions.subList(exceptionsBefore, exceptions.size()));

        // Assert
        final String context = "After a room on another server that had joined muc2 sent a message naming, as its author, someone "
                + "who is not in the room, ";
        Assertions.assertAll(
                () -> Assertions.assertTrue(muc2ToMuc4, context + scene.peer().nickname + " in muc4 on the second server expected to see "
                        + "the message that " + scene.member().nickname + " then sent in muc2, but did not within "
                        + DELIVERY_TIMEOUT.toSeconds() + " seconds."),
                () -> Assertions.assertTrue(muc4ToMuc2, context + scene.member().nickname + " in muc2 on the first server expected to see "
                        + "the message that " + scene.peer().nickname + " then sent in muc4, but did not within "
                        + DELIVERY_TIMEOUT.toSeconds() + " seconds."));
    }

    /**
     * Puts user1 and user2 in muc2 and user4 in muc4, waits until messages cross between the rooms in both directions,
     * and makes a room on the fake node join muc2, with one occupant (a participant with no affiliation).
     */
    private Scene federateWithFakeNode() throws Exception {
        final String id = shortId();
        final Occupant member = join(XMPP1_PORT, XMPP1_DOMAIN, USER_1, PASSWORD, FEDERATED_ROOM_1, USER_1 + "-" + id,
                MucEnterConfiguration.Builder::requestNoHistory);
        final Occupant observer = join(XMPP1_PORT, XMPP1_DOMAIN, USER_2, PASSWORD, FEDERATED_ROOM_1, USER_2 + "-" + id,
                MucEnterConfiguration.Builder::requestNoHistory);
        final Occupant peer = join(XMPP2_PORT, XMPP2_DOMAIN, USER_4, PASSWORD, FEDERATED_ROOM_2, USER_4 + "-" + id,
                MucEnterConfiguration.Builder::requestNoHistory);
        awaitFederation(member, peer);
        awaitFederation(peer, member);
        Assertions.assertTrue(observer.awaitOccupant(peer.nickname, true, DELIVERY_TIMEOUT),
                observer.nickname + " in muc2 did not see " + peer.nickname + " of muc4 in the room, so the test could not show anything.");

        node = FakeFmucNode.connect(fmucPeerComponentAddress(), FMUC_PEER_COMPONENT_DOMAIN, FMUC_PEER_COMPONENT_SECRET);
        nodeRoom = "liar-" + id;
        final NodeOccupant mallory = new NodeOccupant("mallory-" + id, "mallory@" + node.domain() + "/fake");
        nodeOccupants.add(mallory);
        node.sendJoin(nodeRoom, FEDERATED_ROOM_1, mallory.nickname(), mallory.address(), MUCRole.participant.name(), MUCAffiliation.none.name());
        final Optional<FakeFmucNode.JoinResponse> response = node.awaitJoinResponse(nodeRoom, FEDERATED_ROOM_1, JOIN_RESPONSE_TIMEOUT);
        Assertions.assertTrue(response.isPresent(), "muc2 on the first server did not answer the request of a room on the fake FMUC node "
                + node.domain() + " to join it within " + JOIN_RESPONSE_TIMEOUT.toSeconds() + " seconds, so the test could not show anything.");
        Assertions.assertFalse(response.get().isRejected(), () -> "muc2 on the first server refused the request of a room on the fake FMUC node "
                + "to join it (" + response.get().rejection().toXML() + "), so the test could not show anything: a room that no "
                + "administrator named may no longer be able to join muc2 (see FmucAccessIT).");
        logger.info("Observed: in answer to its request to join muc2, the fake node was sent {} occupant presence(s), {} history message(s) "
                        + "and a subject. The occupants' fmuc 'from' addresses: {}. The real addresses of the users, as their clients "
                        + "report them: {} = {}, {} = {}, {} = {}.",
                response.get().occupants().size(), response.get().history().size(), describeOccupantAddresses(response.get().occupants()),
                member.nickname, member.connection.getUser(), observer.nickname, observer.connection.getUser(),
                peer.nickname, peer.connection.getUser());
        return new Scene(member, observer, peer, response.get());
    }

    /**
     * Whether a user was shown a message with the given body as sent by the occupant with the given nickname, waiting
     * for it up to the timeout.
     */
    private static boolean shownAs(Occupant viewer, String body, String nickname, Duration timeout) throws InterruptedException {
        final Optional<Message> message = viewer.awaitBody(body, timeout);
        return message.isPresent() && message.get().getFrom() != null
                && nickname.equals(message.get().getFrom().getResourceOrEmpty().toString());
    }

    /**
     * Whether, and as whom, a user was shown a message with the given body, for the record.
     */
    private static String describeShown(Occupant viewer, String body) {
        synchronized (viewer.received) {
            return viewer.received.stream()
                    .filter(message -> body.equals(message.getBody()))
                    .findFirst()
                    .map(message -> "as sent by '" + message.getFrom().getResourceOrEmpty() + "'")
                    .orElse("not at all");
        }
    }

    /**
     * The nickname and the fmuc 'from' address of each occupant presence, for the record.
     */
    private static String describeOccupantAddresses(List<Presence> occupants) {
        return occupants.stream()
                .map(presence -> presence.getFrom().getResourceOrEmpty() + " = " + FakeFmucNode.fmucFrom(presence))
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private String shortId() {
        return prefix.substring("fmuc-".length(), "fmuc-".length() + 8);
    }

    /**
     * Undoes what the test changed, whether it passed or not: the fake node's occupants leave muc2 and the node
     * disconnects, the users leave, and federation of muc2 and muc4 is switched off and on again, which clears what each
     * server remembers of the test (such as the fake node's room having joined muc2).
     */
    @AfterEach
    void restore() throws Exception {
        if (!isFmuc()) {
            return;
        }
        final List<Exception> problems = new ArrayList<>();
        attempt(problems, () -> {
            if (node != null) {
                for (final NodeOccupant occupant : nodeOccupants) {
                    node.sendLeave(nodeRoom, FEDERATED_ROOM_1, occupant.nickname(), occupant.address());
                }
                final boolean left = node.await(FmucForgedSenderIT::isLeftNotice, LEFT_TIMEOUT).isPresent();
                logger.info("Observed: after the fake node's occupants left, muc2 {} that its room left the federation.", left ? "confirmed" : "did not confirm");
            }
        });
        attempt(problems, () -> {
            if (node != null) {
                node.close();
            }
        });
        node = null;
        nodeOccupants.clear();
        attempt(problems, this::leaveAndDisconnect);
        attempt(problems, () -> CONSOLE_1.setRoomFederation(FEDERATED_ROOM_1, false, FEDERATED_ROOM_2));
        attempt(problems, () -> CONSOLE_2.setRoomFederation(FEDERATED_ROOM_2, false, null));
        attempt(problems, () -> CONSOLE_2.setRoomFederation(FEDERATED_ROOM_2, true, null));
        attempt(problems, () -> CONSOLE_1.setRoomFederation(FEDERATED_ROOM_1, true, FEDERATED_ROOM_2));
        if (!problems.isEmpty()) {
            final IllegalStateException failure = new IllegalStateException("Could not restore the rooms after the test.");
            problems.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private static boolean isLeftNotice(Stanza stanza) {
        return stanza instanceof Presence && stanza.toXML().toString().contains("<left");
    }

    private interface Step {
        void run() throws Exception;
    }

    private static void attempt(List<Exception> problems, Step step) {
        try {
            step.run();
        } catch (Exception e) {
            logger.error("A step of restoring the rooms failed.", e);
            problems.add(e);
        }
    }
}
