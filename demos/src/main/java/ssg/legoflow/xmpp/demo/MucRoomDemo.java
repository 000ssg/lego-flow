package ssg.legoflow.xmpp.demo;

import ssg.legoflow.xmpp.core.JID;
import ssg.legoflow.xmpp.muc.MucMessage;
import ssg.legoflow.xmpp.muc.MucOccupant;
import ssg.legoflow.xmpp.muc.MucRoom;
import ssg.legoflow.xmpp.muc.MucRoomManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Demonstrates Multi-User Chat (XEP-0045) with {@link MucRoomManager}:
 * room join/leave, groupchat messages with listener delivery, occupant
 * tracking, nickname changes, and the moderator/admin role and affiliation
 * updates.
 *
 * <p>The {@link MucRoomManager} is the module's room-side model — it tracks
 * the local user's rooms and handles the inbound room state
 * ({@code handleOccupantJoin} / {@code handleOccupantLeave} /
 * {@code handleMessage}) that the client feeds from presence and
 * groupchat stanzas. This demo drives both the local operations (join,
 * send, nick/role/affiliation, leave) and the inbound handlers, the same
 * split the client-side wiring uses.
 *
 * <p>The earlier {@link DemoXmppAll} covers messaging, presence, roster,
 * the IoT extensions, and PubSub — MUC was the remaining XEP-0045 surface
 * without a demo.
 *
 * @since 0.2.0
 */
public final class MucRoomDemo {

    private static final Logger LOG = LoggerFactory.getLogger(MucRoomDemo.class);

    /**
     * Results from running the full demo.
     *
     * @param joined                true if the room reports joined after {@code join}
     * @param occupantCount         occupants tracked after three joins (self + two inbound)
     * @param messagesDelivered     groupchat messages delivered to the message listener
     * @param roomMessageCount      messages recorded in the room
     * @param nickChangeOk          true if the local nickname changed
     * @param roleChangeOk          true if the moderator role update applied
     * @param affiliationChangeOk   true if the affiliation update applied
     * @param joinPresenceXmlValid  true if the generated join presence carries the MUC namespace and nick
     * @param leftRoom              true if the leave removed the local occupant and un-joined
     */
    public record Results(
            boolean joined,
            int occupantCount,
            int messagesDelivered,
            int roomMessageCount,
            boolean nickChangeOk,
            boolean roleChangeOk,
            boolean affiliationChangeOk,
            boolean joinPresenceXmlValid,
            boolean leftRoom
    ) {}

    /**
     * Runs the MUC demo: join, inbound occupants, messages, nick/role/
     * affiliation updates, and leave.
     *
     * @return the results
     */
    public static Results runAll() {
        var alice = JID.parse("alice@demo.local");
        var manager = new MucRoomManager(alice);
        var roomJid = JID.parse("room@conference.demo.local");

        var messagesDelivered = new AtomicInteger();
        var inboundOccupants = new AtomicInteger();
        manager.addMessageListener(message -> messagesDelivered.incrementAndGet());
        manager.addOccupantListener(occupant -> {
            if (!occupant.nick().equals("alice")) {
                inboundOccupants.incrementAndGet();
            }
        });

        // Join the room as alice
        MucRoom room = manager.join(roomJid, "alice");
        boolean joined = room.isJoined() && "alice".equals(room.getLocalNick());

        // Two other occupants join (the inbound presence path)
        manager.handleOccupantJoin(roomJid, new MucOccupant(
                roomJid.withResource("bob"), JID.parse("bob@demo.local"),
                "bob", MucOccupant.Role.PARTICIPANT, MucOccupant.Affiliation.NONE));
        manager.handleOccupantJoin(roomJid, new MucOccupant(
                roomJid.withResource("carol"), JID.parse("carol@demo.local"),
                "carol", MucOccupant.Role.PARTICIPANT, MucOccupant.Affiliation.NONE));
        int occupantCount = room.getOccupantCount();

        // Groupchat messages: one sent by alice, one inbound from carol
        manager.sendMessage(roomJid, "hello room");
        manager.handleMessage(new MucMessage(
                UUID.randomUUID().toString(), roomJid.withResource("carol"), roomJid,
                "carol says hi", Instant.now()));

        // Nickname change for the local user
        boolean nickChangeOk = manager.changeNick(roomJid, "alice2")
                && "alice2".equals(room.getLocalNick());

        // Moderator + affiliation updates
        boolean roleChangeOk = manager.setRole(roomJid, "carol", MucOccupant.Role.MODERATOR)
                && MucOccupant.Role.MODERATOR.equals(room.getOccupant("carol").role());
        boolean affiliationChangeOk = manager.setAffiliation(roomJid, "bob", MucOccupant.Affiliation.MEMBER)
                && MucOccupant.Affiliation.MEMBER.equals(room.getOccupant("bob").affiliation());

        // The generated join presence carries the XEP-0045 namespace and nick
        String joinXml = manager.generateJoinPresenceXml(roomJid, "alice");
        boolean joinPresenceXmlValid = joinXml.contains(MucRoomManager.NAMESPACE)
                && joinXml.contains("room@conference.demo.local/alice");

        // Leave: removes the local occupant under the (changed) nick
        manager.leave(roomJid);
        boolean leftRoom = !room.isJoined()
                && room.getOccupant("alice2") == null
                && room.getOccupantCount() == 2;

        LOG.info("MUC demo: joined={} occupants={} messages={} roomMessages={} "
                        + "nick={} role={} affiliation={} xml={} left={}",
                joined, occupantCount, messagesDelivered.get(), room.getMessageCount(),
                nickChangeOk, roleChangeOk, affiliationChangeOk, joinPresenceXmlValid, leftRoom);

        return new Results(
                joined,
                occupantCount,
                messagesDelivered.get(),
                room.getMessageCount(),
                nickChangeOk,
                roleChangeOk,
                affiliationChangeOk,
                joinPresenceXmlValid,
                leftRoom);
    }

    /**
     * Runs the demo and prints the results.
     *
     * @param args unused
     */
    public static void main(String[] args) {
        var results = runAll();
        System.out.println("MUC Room Demo Results");
        System.out.println("  joined               : " + results.joined());
        System.out.println("  occupants            : " + results.occupantCount());
        System.out.println("  messages delivered   : " + results.messagesDelivered());
        System.out.println("  room messages        : " + results.roomMessageCount());
        System.out.println("  nick change          : " + results.nickChangeOk());
        System.out.println("  role change          : " + results.roleChangeOk());
        System.out.println("  affiliation change   : " + results.affiliationChangeOk());
        System.out.println("  join presence XML    : " + results.joinPresenceXmlValid());
        System.out.println("  left room            : " + results.leftRoom());
    }
}
