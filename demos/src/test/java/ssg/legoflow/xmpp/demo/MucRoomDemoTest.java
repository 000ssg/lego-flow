package ssg.legoflow.xmpp.demo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link MucRoomDemo} and verifies the XEP-0045 surface: room join,
 * inbound occupant tracking, groupchat message delivery to the listener
 * and the room record, nickname change, moderator role and affiliation
 * updates, the generated join presence, and leave.
 *
 * @since 0.2.0
 */
@Timeout(120)
class MucRoomDemoTest {

    @Test
    void testAllFeatures() {
        // Given: a room manager for alice@demo.local and a room on the demo MUC service
        var results = MucRoomDemo.runAll();

        // Then: the local join registered alice as the room's local occupant
        assertThat(results.joined())
                .as("the room must report joined under the local nick")
                .isTrue();

        // Then: self + the two inbound joins are tracked
        assertThat(results.occupantCount())
                .as("alice + bob + carol")
                .isEqualTo(3);

        // Then: both messages (sent + inbound) were delivered and recorded
        assertThat(results.messagesDelivered())
                .as("the message listener must receive both groupchat messages")
                .isEqualTo(2);
        assertThat(results.roomMessageCount())
                .as("the room must record both messages")
                .isEqualTo(2);

        // Then: nick, role, and affiliation updates applied
        assertThat(results.nickChangeOk())
                .as("the local nick must change to alice2")
                .isTrue();
        assertThat(results.roleChangeOk())
                .as("carol must become a moderator")
                .isTrue();
        assertThat(results.affiliationChangeOk())
                .as("bob must become a member")
                .isTrue();

        // Then: the join presence carries the XEP-0045 namespace and the full occupant JID
        assertThat(results.joinPresenceXmlValid())
                .isTrue();

        // Then: the leave un-joined and removed the local occupant under the changed nick
        assertThat(results.leftRoom())
                .as("leave must remove alice2 and un-join, leaving bob + carol")
                .isTrue();
    }
}
