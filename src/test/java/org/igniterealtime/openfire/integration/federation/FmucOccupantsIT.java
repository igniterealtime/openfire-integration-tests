package org.igniterealtime.openfire.integration.federation;

import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smackx.muc.MucEnterConfiguration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.igniterealtime.openfire.integration.federation.FederatedTestEnvironment.*;

/**
 * Integration tests of what the occupants of a room in FMUC (XEP-0289, federated MUC) see of the room on the other
 * server: its occupants joining, leaving and changing their presence, its subject, and its history.
 *
 * Most tests first put one user in each federated room and wait until messages cross in both directions, so that
 * federation is in place ({@link #federate()}); the user who acts or joins afterwards is a third user. Tests whose
 * names start with "joinerWhoStartsFederation" instead have a user join the room on the first server while that room
 * has no occupants, so that the join itself starts federation.
 *
 * Each run of a test gives its users nicknames of their own, so that an occupant left behind by an earlier test cannot
 * satisfy, or upset, an assertion. The subject of a room can be changed only by a moderator ({@code canchangesubject}
 * is 0 in the seed data), so the subject tests change it as the administrator of a server, who owns that server's
 * rooms and is therefore a moderator in them.
 *
 * The tests assert what an occupant sees, not the FMUC elements that the servers exchange. Several of them fail on
 * Openfire 5.2.0 and earlier, as FMUC is an experimental feature with known defects.
 */
@Tag("fmuc")
public class FmucOccupantsIT extends BaseFmucIT {

    // How many messages of history a joining user asks for.
    private static final int HISTORY_STANZAS = 20;

    /**
     * One side of the federation: a server, its federated room, and the users that tests use on it.
     */
    private record Side(String description, int port, String domain, String room, String anchorUser, String otherUser) {
        String where() {
            return room.substring(0, room.indexOf('@')) + " on " + description;
        }
    }

    private static final Side FIRST = new Side("the first server", XMPP1_PORT, XMPP1_DOMAIN, FEDERATED_ROOM_1, USER_1, USER_2);
    private static final Side SECOND = new Side("the second server", XMPP2_PORT, XMPP2_DOMAIN, FEDERATED_ROOM_2, USER_4, USER_3);

    /**
     * One user in each federated room, with federation between the rooms carrying messages in both directions.
     */
    private record Federated(Occupant first, Occupant second) {
        Occupant on(Side side) {
            return side == FIRST ? first : second;
        }
    }

    // --- Occupants joining ---------------------------------------------------------------------------------------

    /**
     * A user who joins muc2 on the first server is seen as an occupant by a user in muc4 on the second.
     */
    @Test
    void occupantJoiningOnFirstServerIsSeenOnSecondServer() throws Exception {
        assertJoinSeen(FIRST, SECOND);
    }

    /**
     * A user who joins muc4 on the second server is seen as an occupant by a user in muc2 on the first.
     */
    @Test
    void occupantJoiningOnSecondServerIsSeenOnFirstServer() throws Exception {
        assertJoinSeen(SECOND, FIRST);
    }

    private void assertJoinSeen(Side joinSide, Side observerSide) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant observer = federated.on(observerSide);

        // Act
        final Occupant joiner = joinUser(joinSide, joinSide.otherUser());

        // Assert
        Assertions.assertTrue(observer.awaitOccupant(joiner.nickname, true, DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " expected to see " + joiner.nickname + ", who joined "
                + joinSide.where() + ", among the occupants of the room, but did not within "
                + DELIVERY_TIMEOUT.toSeconds() + " seconds. The occupants they saw: " + observer.describeOccupants() + ".");
    }

    // --- Occupants leaving ---------------------------------------------------------------------------------------

    /**
     * A user who leaves muc2 on the first server is seen leaving by a user in muc4 on the second.
     */
    @Test
    void occupantLeavingOnFirstServerIsSeenLeavingOnSecondServer() throws Exception {
        assertLeaveSeen(FIRST, SECOND);
    }

    /**
     * A user who leaves muc4 on the second server is seen leaving by a user in muc2 on the first.
     */
    @Test
    void occupantLeavingOnSecondServerIsSeenLeavingOnFirstServer() throws Exception {
        assertLeaveSeen(SECOND, FIRST);
    }

    private void assertLeaveSeen(Side leaveSide, Side observerSide) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant observer = federated.on(observerSide);
        final Occupant leaver = joinUser(leaveSide, leaveSide.otherUser());
        Assertions.assertTrue(observer.awaitOccupant(leaver.nickname, true, DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " never saw " + leaver.nickname + " join " + leaveSide.where()
                + ", so the test could not show whether they see them leave.");

        // Act
        leaver.room.leave();

        // Assert
        Assertions.assertTrue(observer.awaitOccupant(leaver.nickname, false, DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " expected to see " + leaver.nickname + " leave after they left "
                + leaveSide.where() + ", but " + leaver.nickname + " was still listed as an occupant "
                + DELIVERY_TIMEOUT.toSeconds() + " seconds later. Presences received from " + leaver.nickname + ": "
                + observer.describePresencesOf(leaver.nickname) + ".");
    }

    // --- Late joiners seeing the occupants of the other server ----------------------------------------------------

    /**
     * A user who joins muc4 on the second server while federation is in place sees the occupant already in muc2 on
     * the first.
     */
    @Test
    void lateJoinerOnSecondServerSeesOccupantsOfFirstServer() throws Exception {
        assertLateJoinerSeesOccupant(SECOND, FIRST);
    }

    /**
     * A user who joins muc2 on the first server while federation is in place sees the occupant already in muc4 on the
     * second.
     */
    @Test
    void lateJoinerOnFirstServerSeesOccupantsOfSecondServer() throws Exception {
        assertLateJoinerSeesOccupant(FIRST, SECOND);
    }

    private void assertLateJoinerSeesOccupant(Side joinSide, Side otherSide) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant present = federated.on(otherSide);

        // Act
        final Occupant joiner = joinUser(joinSide, joinSide.otherUser());

        // Assert
        Assertions.assertTrue(joiner.awaitOccupant(present.nickname, true, DELIVERY_TIMEOUT),
                "A user who joined " + joinSide.where() + " expected to see " + present.nickname + ", who was already in "
                + otherSide.where() + ", among the occupants of the room, but did not within "
                + DELIVERY_TIMEOUT.toSeconds() + " seconds. The occupants they saw: " + joiner.describeOccupants() + ".");
    }

    /**
     * A user whose join of an empty muc2 on the first server starts federation sees the occupant already in muc4 on
     * the second.
     */
    @Test
    void joinerWhoStartsFederationOnFirstServerSeesOccupantsOfSecondServer() throws Exception {
        // Arrange
        final Occupant present = joinUser(SECOND, SECOND.anchorUser());

        // Act
        final Occupant joiner = joinUser(FIRST, FIRST.anchorUser());

        // Assert
        Assertions.assertTrue(joiner.awaitOccupant(present.nickname, true, FEDERATION_TIMEOUT),
                "A user who joined " + FIRST.where() + " (starting federation) expected to see " + present.nickname
                + ", who was already in " + SECOND.where() + ", among the occupants of the room, but did not within "
                + FEDERATION_TIMEOUT.toSeconds() + " seconds. The occupants they saw: " + joiner.describeOccupants() + ".");
    }

    /**
     * A user whose join of an empty muc2 on the first server starts federation is seen as an occupant by a user
     * already in muc4 on the second.
     */
    @Test
    void joinerWhoStartsFederationOnFirstServerIsSeenOnSecondServer() throws Exception {
        // Arrange
        final Occupant present = joinUser(SECOND, SECOND.anchorUser());

        // Act
        final Occupant joiner = joinUser(FIRST, FIRST.anchorUser());

        // Assert
        Assertions.assertTrue(present.awaitOccupant(joiner.nickname, true, FEDERATION_TIMEOUT),
                "A user in " + SECOND.where() + " expected to see " + joiner.nickname + ", whose join of "
                + FIRST.where() + " started federation, among the occupants of the room, but did not within "
                + FEDERATION_TIMEOUT.toSeconds() + " seconds. The occupants they saw: " + present.describeOccupants() + ".");
    }

    // --- Presence status -----------------------------------------------------------------------------------------

    /**
     * An occupant of muc2 on the first server who changes from available to away, with a status text, is seen as
     * away, with that text, by a user in muc4 on the second.
     */
    @Test
    void statusChangeOnFirstServerIsSeenOnSecondServer() throws Exception {
        assertStatusChangeSeen(FIRST, SECOND);
    }

    /**
     * An occupant of muc4 on the second server who changes from available to away, with a status text, is seen as
     * away, with that text, by a user in muc2 on the first.
     */
    @Test
    void statusChangeOnSecondServerIsSeenOnFirstServer() throws Exception {
        assertStatusChangeSeen(SECOND, FIRST);
    }

    private void assertStatusChangeSeen(Side changeSide, Side observerSide) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant changer = federated.on(changeSide);
        final Occupant observer = federated.on(observerSide);
        final String status = prefix + "away";

        // Act
        changer.room.changeAvailabilityStatus(status, Presence.Mode.away);

        // Assert
        Assertions.assertTrue(changer.awaitOccupantPresence(changer.nickname, isAway(status), DELIVERY_TIMEOUT),
                changer.nickname + " did not see their own change to away in " + changeSide.where()
                + ", so the test could not show anything. Their own presences: " + changer.describePresencesOf(changer.nickname) + ".");
        Assertions.assertTrue(observer.awaitOccupantPresence(changer.nickname, isAway(status), DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " expected to see " + changer.nickname + " as away, with the status '"
                + status + "', after " + changer.nickname + " changed to away in " + changeSide.where()
                + ", but did not within " + DELIVERY_TIMEOUT.toSeconds() + " seconds. Presences they received from "
                + changer.nickname + ": " + observer.describePresencesOf(changer.nickname) + ".");
    }

    /**
     * A user who joins muc2 on the first server while away, with a status text, is seen as away, with that text, by a
     * user in muc4 on the second.
     */
    @Test
    void occupantJoiningAwayOnFirstServerIsSeenAwayOnSecondServer() throws Exception {
        assertJoinAwaySeen(FIRST, SECOND);
    }

    /**
     * A user who joins muc4 on the second server while away, with a status text, is seen as away, with that text, by a
     * user in muc2 on the first.
     */
    @Test
    void occupantJoiningAwayOnSecondServerIsSeenAwayOnFirstServer() throws Exception {
        assertJoinAwaySeen(SECOND, FIRST);
    }

    private void assertJoinAwaySeen(Side joinSide, Side observerSide) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant observer = federated.on(observerSide);
        final String status = prefix + "away-on-joining";

        // Act
        final Occupant joiner = join(joinSide, joinSide.otherUser(), PASSWORD, builder -> builder.requestNoHistory()
                .withPresence(presence -> presence.setMode(Presence.Mode.away).setStatus(status)));

        // Assert
        Assertions.assertTrue(observer.awaitOccupant(joiner.nickname, true, DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " never saw " + joiner.nickname + " join " + joinSide.where()
                + ", so the test could not show whether they see them as away.");
        Assertions.assertTrue(observer.awaitOccupantPresence(joiner.nickname, isAway(status), DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " expected to see " + joiner.nickname + ", who joined "
                + joinSide.where() + " while away, as away with the status '" + status + "', but did not within "
                + DELIVERY_TIMEOUT.toSeconds() + " seconds. Presences they received from " + joiner.nickname + ": "
                + observer.describePresencesOf(joiner.nickname) + ".");
    }

    // --- Subject -------------------------------------------------------------------------------------------------

    /**
     * A subject that a moderator sets in muc2 on the first server is seen by a user in muc4 on the second.
     */
    @Test
    void subjectChangedOnFirstServerIsSeenOnSecondServer() throws Exception {
        assertSubjectChangeSeen(FIRST, SECOND);
    }

    /**
     * A subject that a moderator sets in muc4 on the second server is seen by a user in muc2 on the first.
     */
    @Test
    void subjectChangedOnSecondServerIsSeenOnFirstServer() throws Exception {
        assertSubjectChangeSeen(SECOND, FIRST);
    }

    private void assertSubjectChangeSeen(Side changeSide, Side observerSide) throws Exception {
        // Arrange
        final Occupant moderator = joinAdmin(changeSide);
        final Occupant observer = joinUser(observerSide, observerSide.anchorUser());
        awaitFederation(moderator, observer);
        awaitFederation(observer, moderator);
        final String subject = prefix + "subject";

        // Act
        changeSubject(moderator, changeSide, subject);

        // Assert
        Assertions.assertTrue(observer.awaitSubject(subject, DELIVERY_TIMEOUT),
                "A user in " + observerSide.where() + " expected to see the subject change to '" + subject
                + "', set by a moderator in " + changeSide.where() + ", but did not within "
                + DELIVERY_TIMEOUT.toSeconds() + " seconds. Subjects they received: " + observer.describeSubjects() + ".");
    }

    /**
     * A user who joins muc4 on the second server is told the current subject, which a moderator set in muc2 on the
     * first server while federation was in place.
     */
    @Test
    void lateJoinerOnSecondServerReceivesSubjectSetOnFirstServer() throws Exception {
        assertLateJoinerReceivesSubject(FIRST, SECOND);
    }

    /**
     * A user who joins muc2 on the first server is told the current subject, which a moderator set in muc4 on the
     * second server while federation was in place.
     */
    @Test
    void lateJoinerOnFirstServerReceivesSubjectSetOnSecondServer() throws Exception {
        assertLateJoinerReceivesSubject(SECOND, FIRST);
    }

    private void assertLateJoinerReceivesSubject(Side changeSide, Side joinSide) throws Exception {
        // Arrange: federation stays in place throughout, as the observer stays in the room on the joining side.
        final Occupant moderator = joinAdmin(changeSide);
        final Occupant observer = joinUser(joinSide, joinSide.anchorUser());
        awaitFederation(moderator, observer);
        awaitFederation(observer, moderator);
        final String subject = prefix + "subject";
        changeSubject(moderator, changeSide, subject);
        Assertions.assertTrue(observer.awaitSubject(subject, DELIVERY_TIMEOUT),
                "A user in " + joinSide.where() + " did not see the subject change to '" + subject + "', set in "
                + changeSide.where() + ", so the test could not show what a later joiner is told. Subjects they received: "
                + observer.describeSubjects() + ".");

        // Act
        final Occupant joiner = joinUser(joinSide, joinSide.otherUser());

        // Assert
        Assertions.assertTrue(joiner.awaitSubject(subject, DELIVERY_TIMEOUT),
                "A user who joined " + joinSide.where() + " expected to be told the room's current subject, '" + subject
                + "', set by a moderator in " + changeSide.where() + " while federation was in place, but was told "
                + joiner.describeSubjects() + " instead (within " + DELIVERY_TIMEOUT.toSeconds() + " seconds).");
    }

    /**
     * A user whose join of an empty muc2 on the first server starts federation is told the subject that a moderator
     * set in muc4 on the second server before federation was in place.
     */
    @Test
    void joinerWhoStartsFederationOnFirstServerReceivesSubjectSetOnSecondServer() throws Exception {
        // Arrange
        final Occupant moderator = joinAdmin(SECOND);
        final String subject = prefix + "subject";
        changeSubject(moderator, SECOND, subject);

        // Act
        final Occupant joiner = joinUser(FIRST, FIRST.anchorUser());

        // Assert
        Assertions.assertTrue(joiner.awaitSubject(subject, FEDERATION_TIMEOUT),
                "A user whose join of " + FIRST.where() + " started federation expected to be told the room's current "
                + "subject, '" + subject + "', set by a moderator in " + SECOND.where() + ", but was told "
                + joiner.describeSubjects() + " instead (within " + FEDERATION_TIMEOUT.toSeconds() + " seconds).");
    }

    // --- History on joining --------------------------------------------------------------------------------------

    /**
     * A user who joins muc4 on the second server, asking for history, receives a message that was sent in muc2 on the
     * first server, while federation was in place, before they joined.
     */
    @Test
    void lateJoinerOnSecondServerReceivesHistoryFromFirstServer() throws Exception {
        assertLateJoinerReceivesHistory(FIRST, SECOND);
    }

    /**
     * A user who joins muc2 on the first server, asking for history, receives a message that was sent in muc4 on the
     * second server, while federation was in place, before they joined.
     */
    @Test
    void lateJoinerOnFirstServerReceivesHistoryFromSecondServer() throws Exception {
        assertLateJoinerReceivesHistory(SECOND, FIRST);
    }

    private void assertLateJoinerReceivesHistory(Side sendSide, Side joinSide) throws Exception {
        // Arrange
        final Federated federated = federate();
        final Occupant sender = federated.on(sendSide);
        final Occupant receiver = federated.on(joinSide);
        final String body = prefix + "history";
        sender.room.sendMessage(body);
        Assertions.assertTrue(receiver.awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "A user in " + joinSide.where() + " did not see the message sent in " + sendSide.where()
                + ", so the test could not show what a later joiner receives as history.");

        // Act
        final Occupant joiner = joinWithHistory(joinSide, joinSide.otherUser());

        // Assert
        Assertions.assertTrue(joiner.awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "A user who joined " + joinSide.where() + " asking for the last " + HISTORY_STANZAS
                + " messages expected to receive, as history, a message sent in " + sendSide.where()
                + " just before they joined, while federation was in place, but did not within "
                + DELIVERY_TIMEOUT.toSeconds() + " seconds. They received " + joiner.received.size() + " messages.");
    }

    /**
     * A user whose join of an empty muc2 on the first server starts federation, asking for history, receives a message
     * that was sent in muc4 on the second server before federation was in place.
     */
    @Test
    void joinerWhoStartsFederationOnFirstServerReceivesHistoryOfSecondServer() throws Exception {
        // Arrange
        final Occupant sender = joinUser(SECOND, SECOND.anchorUser());
        final String body = prefix + "history";
        sender.room.sendMessage(body);
        Assertions.assertTrue(sender.awaitBody(body, DELIVERY_TIMEOUT).isPresent(),
                "The sender did not see their own message in " + SECOND.where() + ", so the test could not show anything.");

        // Act
        final Occupant joiner = joinWithHistory(FIRST, FIRST.anchorUser());

        // Assert
        Assertions.assertTrue(joiner.awaitBody(body, FEDERATION_TIMEOUT).isPresent(),
                "A user whose join of " + FIRST.where() + " started federation, asking for the last " + HISTORY_STANZAS
                + " messages, expected to receive, as history, a message sent in " + SECOND.where()
                + " before they joined, but did not within " + FEDERATION_TIMEOUT.toSeconds() + " seconds. They received "
                + joiner.received.size() + " messages.");
    }

    // --- Helpers -------------------------------------------------------------------------------------------------

    /**
     * Puts one user in each federated room, and waits until messages cross between the rooms in both directions.
     */
    private Federated federate() throws Exception {
        final Occupant first = joinUser(FIRST, FIRST.anchorUser());
        final Occupant second = joinUser(SECOND, SECOND.anchorUser());
        awaitFederation(first, second);
        awaitFederation(second, first);
        return new Federated(first, second);
    }

    private Occupant joinUser(Side side, String user) throws Exception {
        return join(side, user, PASSWORD, MucEnterConfiguration.Builder::requestNoHistory);
    }

    private Occupant joinWithHistory(Side side, String user) throws Exception {
        return join(side, user, PASSWORD, builder -> builder.requestMaxStanzasHistory(HISTORY_STANZAS));
    }

    /**
     * Joins the federated room of a server as that server's administrator, who owns the room and so is a moderator.
     */
    private Occupant joinAdmin(Side side) throws Exception {
        return join(side, ADMIN, ADMIN_PASSWORD, MucEnterConfiguration.Builder::requestNoHistory);
    }

    /**
     * Joins the federated room of a server with a nickname of this run of the test: the username, then a part of the
     * run's prefix.
     */
    private Occupant join(Side side, String user, String password, Consumer<MucEnterConfiguration.Builder> enter) throws Exception {
        final String nickname = user + "-" + prefix.substring("fmuc-".length(), "fmuc-".length() + 8);
        return join(side.port(), side.domain(), user, password, side.room(), nickname, enter);
    }

    private static void changeSubject(Occupant moderator, Side side, String subject) {
        Assertions.assertDoesNotThrow(() -> moderator.room.changeSubject(subject),
                moderator.nickname + ", a moderator of " + side.where() + ", could not change its subject, so the test could not show anything.");
    }

    private static Predicate<Presence> isAway(String status) {
        return presence -> presence.getMode() == Presence.Mode.away && status.equals(presence.getStatus());
    }
}
