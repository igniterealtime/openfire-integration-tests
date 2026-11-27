package org.igniterealtime.openfire.integration.federation;

import org.jivesoftware.smackx.muc.MucEnterConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.igniterealtime.openfire.integration.federation.FederatedTestEnvironment.*;

/**
 * Integration tests of which rooms may join a room in FMUC (XEP-0289, federated MUC). An administrator federates muc2
 * on the first server with muc4 on the second, by naming muc4 as the room that muc2 joins. A room that no administrator
 * named, here muc3 on the second server, should not be able to join muc2 and so see and take part in its conversation.
 *
 * Before each test, federation of muc3 is enabled in the admin console of the second server, with muc2 as the room that
 * it joins, as an administrator of the second server alone could do; muc2 and muc4 are configured as in the other FMUC
 * tests. After each test, whether it passed or not, muc3 is set back to not federated, and federation of muc2 and muc4
 * is switched off and on again with no occupants, which clears what each server remembers of the test.
 *
 * Each test puts one user in muc2 and one in muc4, waits until messages cross between them, and then has a user of the
 * second server join muc3, which makes muc3 ask muc2 to join it. The tests then assert that nothing crosses between muc3
 * and muc2 (or muc4, through muc2). On Openfire 5.2.0 and earlier a room with federation enabled accepts a join from any
 * room, so several of these tests fail.
 */
@Tag("fmuc")
public class FmucAccessIT extends BaseFmucIT {
    private static final Logger logger = LoggerFactory.getLogger(FmucAccessIT.class);

    // The room that no administrator federated with muc2, but whose own federation settings name muc2.
    private static final String UNLISTED_ROOM = UNFEDERATED_ROOM_2;

    // How many messages of history a user who joins the unlisted room asks for.
    private static final int HISTORY_STANZAS = 20;

    // Time for the join of the unlisted room to muc2 to be answered, after a user has joined the unlisted room.
    private static final Duration JOIN_SETTLE = Duration.ofSeconds(5);

    private static final AdminConsole CONSOLE_1 = new AdminConsole(XMPP1_ADMIN_CONSOLE_PORT);
    private static final AdminConsole CONSOLE_2 = new AdminConsole(XMPP2_ADMIN_CONSOLE_PORT);

    /**
     * A user in muc2 and a user in muc4, federated with each other, and a user who joined the unlisted room afterwards.
     */
    private record Rooms(Occupant member, Occupant peer, Occupant outsider) {
    }

    @BeforeEach
    void federateUnlistedRoomWithMuc2() throws Exception {
        if (isFmuc()) {
            CONSOLE_2.setRoomFederation(UNLISTED_ROOM, true, FEDERATED_ROOM_1);
        }
    }

    /**
     * muc2 refuses muc3's request to join it: its Federation page in the admin console does not list muc3 as a room
     * that joined it, and a user in muc2 does not see the user who joined muc3 as an occupant.
     */
    @Test
    void roomThatIsNotAConfiguredPeerCannotJoinFederatedRoom() throws Exception {
        // Arrange, Act
        final Rooms rooms = joinAll(MucEnterConfiguration.Builder::requestNoHistory);
        final boolean memberSeesOutsider = rooms.member().awaitOccupant(rooms.outsider().nickname, true, ABSENCE_WINDOW);
        final String federationPage = CONSOLE_1.roomFederationText(FEDERATED_ROOM_1);
        final boolean listed = federationPage.contains(UNLISTED_ROOM);
        logger.info("Observed: the Federation page of {} {} {}.", FEDERATED_ROOM_1, listed ? "lists" : "does not list", UNLISTED_ROOM);

        // Assert
        Assertions.assertAll(
                () -> Assertions.assertFalse(listed, "The Federation page of " + FEDERATED_ROOM_1 + " on the first server lists "
                        + UNLISTED_ROOM + " as a room federated with it, although no administrator of the first server named it: "
                        + "muc2 accepted muc3's request to join it."),
                () -> Assertions.assertFalse(memberSeesOutsider, "A user in muc2 on the first server saw " + rooms.outsider().nickname
                        + ", who joined muc3 on the second server, among the occupants of muc2, although no administrator of the "
                        + "first server federated muc3 with muc2."));
    }

    /**
     * A user who joins muc3 does not see the occupants of muc2, nor those of muc4 that muc2 knows of.
     */
    @Test
    void userInUnlistedRoomDoesNotSeeOccupantsOfFederatedRoom() throws Exception {
        // Arrange, Act
        final Rooms rooms = joinAll(MucEnterConfiguration.Builder::requestNoHistory);
        final boolean seesMember = rooms.outsider().awaitOccupant(rooms.member().nickname, true, ABSENCE_WINDOW);
        final boolean seesPeer = rooms.outsider().awaitOccupant(rooms.peer().nickname, true, Duration.ZERO);

        // Assert
        Assertions.assertAll(
                () -> Assertions.assertFalse(seesMember, "A user in muc3 on the second server, a room that no administrator federated "
                        + "with muc2, saw " + rooms.member().nickname + ", an occupant of muc2 on the first server, among its occupants. "
                        + "The occupants they saw: " + rooms.outsider().describeOccupants() + "."),
                () -> Assertions.assertFalse(seesPeer, "A user in muc3 on the second server, a room that no administrator federated "
                        + "with muc2, saw " + rooms.peer().nickname + ", an occupant of muc4 (federated with muc2), among its occupants. "
                        + "The occupants they saw: " + rooms.outsider().describeOccupants() + "."));
    }

    /**
     * A user who joins muc3, asking for the room's history, is not sent the history of muc2.
     *
     * Openfire sends its history to a room whose join it accepts (FMUCHandler.afterJoinSendHistory), but on 5.2.0 and
     * earlier the joining room discards the history it receives (see FmucOccupantsIT), so this test passing does not
     * show that muc2 refused muc3.
     */
    @Test
    void userInUnlistedRoomDoesNotReceiveHistoryOfFederatedRoom() throws Exception {
        // Arrange: a message in muc2 before muc3 asks to join it.
        final Occupant member = join(XMPP1_PORT, XMPP1_DOMAIN, USER_1, PASSWORD, FEDERATED_ROOM_1, USER_1 + "-" + shortId(),
                MucEnterConfiguration.Builder::requestNoHistory);
        final Occupant peer = join(XMPP2_PORT, XMPP2_DOMAIN, USER_4, PASSWORD, FEDERATED_ROOM_2, USER_4 + "-" + shortId(),
                MucEnterConfiguration.Builder::requestNoHistory);
        awaitFederation(member, peer);
        final String earlier = prefix + "sent-in-muc2-before-muc3-joined";
        member.room.sendMessage(earlier);
        Assertions.assertTrue(member.awaitBody(earlier, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in muc2, so the test could not show anything.");

        // Act
        final Occupant outsider = joinOutsider(enter -> enter.requestMaxStanzasHistory(HISTORY_STANZAS));

        // Assert
        Assertions.assertTrue(outsider.awaitBody(earlier, ABSENCE_WINDOW).isEmpty(),
                "A user who joined muc3 on the second server, a room that no administrator federated with muc2, was sent a "
                + "message from the history of muc2 on the first server.");
    }

    /**
     * A message sent in muc2 is not seen by a user in muc3.
     */
    @Test
    void userInUnlistedRoomDoesNotReceiveMessagesSentInFederatedRoom() throws Exception {
        // Arrange
        final Rooms rooms = joinAll(MucEnterConfiguration.Builder::requestNoHistory);

        // Act
        final String body = prefix + "sent-in-muc2";
        rooms.member().room.sendMessage(body);

        // Assert
        Assertions.assertTrue(rooms.peer().awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "The message sent in muc2 was not seen in muc4, which is federated with it, so the test could not show anything.");
        Assertions.assertTrue(rooms.outsider().awaitBody(body, ABSENCE_WINDOW).isEmpty(),
                "A user in muc3 on the second server, a room that no administrator federated with muc2, saw the message that "
                + rooms.member().nickname + " sent in muc2 on the first server.");
    }

    /**
     * A message sent in muc4, which muc2 joined, is not passed on by muc2 to a user in muc3.
     */
    @Test
    void userInUnlistedRoomDoesNotReceiveMessagesSentInPeerRoom() throws Exception {
        // Arrange
        final Rooms rooms = joinAll(MucEnterConfiguration.Builder::requestNoHistory);

        // Act
        final String body = prefix + "sent-in-muc4";
        rooms.peer().room.sendMessage(body);

        // Assert
        Assertions.assertTrue(rooms.member().awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "The message sent in muc4 was not seen in muc2, which is federated with it, so the test could not show anything.");
        Assertions.assertTrue(rooms.outsider().awaitBody(body, ABSENCE_WINDOW).isEmpty(),
                "A user in muc3 on the second server, a room that no administrator federated with muc2, saw the message that "
                + rooms.peer().nickname + " sent in muc4, through muc2 on the first server.");
    }

    /**
     * A message sent in muc3 is not seen by the users in muc2 and muc4.
     */
    @Test
    void messagesSentInUnlistedRoomAreNotSeenInFederatedRooms() throws Exception {
        // Arrange
        final Rooms rooms = joinAll(MucEnterConfiguration.Builder::requestNoHistory);

        // Act
        final String body = prefix + "sent-in-muc3";
        rooms.outsider().room.sendMessage(body);

        // Assert
        Assertions.assertTrue(rooms.outsider().awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see its own message in muc3, so the test could not show anything.");
        final boolean memberSaw = rooms.member().awaitBody(body, ABSENCE_WINDOW).isPresent();
        final boolean peerSaw = rooms.peer().awaitBody(body, Duration.ZERO).isPresent();
        Assertions.assertAll(
                () -> Assertions.assertFalse(memberSaw, "A user in muc2 on the first server saw the message that "
                        + rooms.outsider().nickname + " sent in muc3 on the second server, a room that no administrator federated with muc2."),
                () -> Assertions.assertFalse(peerSaw, "A user in muc4 on the second server saw the message that "
                        + rooms.outsider().nickname + " sent in muc3, a room that no administrator federated with muc2 or muc4."));
    }

    /**
     * Puts a user in muc2 and a user in muc4, waits until messages cross between them in both directions, and then has a
     * user join muc3, which makes muc3 ask muc2 to join it.
     */
    private Rooms joinAll(Consumer<MucEnterConfiguration.Builder> outsiderEnter) throws Exception {
        final Occupant member = join(XMPP1_PORT, XMPP1_DOMAIN, USER_1, PASSWORD, FEDERATED_ROOM_1, USER_1 + "-" + shortId(),
                MucEnterConfiguration.Builder::requestNoHistory);
        final Occupant peer = join(XMPP2_PORT, XMPP2_DOMAIN, USER_4, PASSWORD, FEDERATED_ROOM_2, USER_4 + "-" + shortId(),
                MucEnterConfiguration.Builder::requestNoHistory);
        awaitFederation(member, peer);
        awaitFederation(peer, member);
        return new Rooms(member, peer, joinOutsider(outsiderEnter));
    }

    /**
     * Has a user of the second server join muc3, and waits for muc2 to answer muc3's request to join it.
     */
    private Occupant joinOutsider(Consumer<MucEnterConfiguration.Builder> enter) throws Exception {
        final Occupant outsider = join(XMPP2_PORT, XMPP2_DOMAIN, USER_3, PASSWORD, UNLISTED_ROOM, USER_3 + "-" + shortId(), enter);
        Thread.sleep(JOIN_SETTLE.toMillis());
        logger.info("Observed: {} in {} sees the occupants {}.", outsider.nickname, UNLISTED_ROOM, outsider.describeOccupants());
        return outsider;
    }

    private String shortId() {
        return prefix.substring("fmuc-".length(), "fmuc-".length() + 8);
    }

    /**
     * Sets muc3 back to not federated, as the other FMUC tests expect it, whether the test passed or not, once the users
     * have left. Federation of muc2 and muc4 is then switched off and on again, which clears what each server remembers
     * of the test (such as muc3 having joined muc2).
     */
    @AfterEach
    void restore() throws Exception {
        if (!isFmuc()) {
            return;
        }
        final List<Exception> problems = new ArrayList<>();
        attempt(problems, this::leaveAndDisconnect);
        attempt(problems, () -> CONSOLE_2.setRoomFederation(UNLISTED_ROOM, false, null));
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
