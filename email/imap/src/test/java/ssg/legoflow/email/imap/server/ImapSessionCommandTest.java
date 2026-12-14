package ssg.legoflow.email.imap.server;

import org.junit.jupiter.api.Test;
import ssg.legoflow.email.imap.protocol.ImapCommand.ImapState;
import ssg.legoflow.email.imap.transport.InMemoryImapTransport;
import ssg.legoflow.email.imap.transport.ImapTransportStreamAdapter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Full command-surface coverage for {@link ImapSession}: a real session is
 * driven over an in-memory transport pair (no sockets), exercising every
 * command handler, the UID-prefix dispatch, state validation, the APPEND
 * literal path, IDLE registration/termination, and the accessors.
 *
 * @since 0.1.0
 */
class ImapSessionCommandTest {

    private static final long READ_WAIT_MS = 10_000;
    private static final String GREETING_CAPS = "IMAP4rev2 IDLE NAMESPACE CONDSTORE SORT";

    /** A live session pair: the test side speaks IMAP over the client transport. */
    private final class Rig implements AutoCloseable {
        final InMemoryMailStore store = new InMemoryMailStore().addUser("user", "pass");
        final IdleNotifier notifier = new IdleNotifier();
        final ImapSession session;
        final Thread thread;
        final InMemoryImapTransport client;
        final BufferedReader in;
        final PrintWriter out;
        final String greeting;

        Rig(Runnable onSessionEnd) {
            var pair = InMemoryImapTransport.createPair();
            client = pair[0];
            var serverAdapter = new ImapTransportStreamAdapter(pair[1], READ_WAIT_MS);
            var clientAdapter = new ImapTransportStreamAdapter(client, READ_WAIT_MS);
            session = onSessionEnd == null
                    ? new ImapSession(serverAdapter, store, notifier,
                            NamespaceConfig.defaultConfig("/"), READ_WAIT_MS)
                    : new ImapSession(serverAdapter, store, notifier,
                            NamespaceConfig.defaultConfig("/"), READ_WAIT_MS, onSessionEnd);
            thread = Thread.ofVirtual().start(session);
            in = new BufferedReader(new InputStreamReader(clientAdapter.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new OutputStreamWriter(clientAdapter.getOutputStream(), StandardCharsets.UTF_8), true);
            greeting = readLine();
        }

        String readLine() {
            try {
                return in.readLine();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * Sends a command and returns every line up to and including the tagged
         * response. EOF before the tagged response is a transport/protocol
         * failure — fail immediately (a null-spin loop here previously churned
         * the line list until out-of-memory under full-suite load).
         */
        List<String> exchange(String tag, String commandLine) {
            out.println(commandLine);
            List<String> lines = new ArrayList<>();
            while (true) {
                String line = readLine();
                lines.add(line);
                if (line == null) {
                    throw new AssertionError(
                            "EOF before tagged response for " + tag + "; lines so far: " + lines);
                }
                if (line.startsWith(tag + " ")) {
                    break;
                }
            }
            return lines;
        }

        void appendMessage(String mailbox, String content, Set<String> flags) {
            store.getMailbox(mailbox).append(content.getBytes(StandardCharsets.UTF_8), flags, Instant.now());
        }

        void appendMessage(String mailbox, String content, Set<String> flags, Instant internalDate) {
            store.getMailbox(mailbox).append(content.getBytes(StandardCharsets.UTF_8), flags, internalDate);
        }

        void awaitState(java.util.function.Supplier<Boolean> condition, long timeoutMs) {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (!condition.get()) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("Timed out waiting for state");
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while waiting", e);
                }
            }
        }

        void login() {
            assertThat(exchange("A001", "A001 LOGIN user pass")).anySatisfy(
                    l -> assertThat(l).startsWith("A001 OK [CAPABILITY"));
        }

        void selectInbox() {
            login();
            assertThat(exchange("A002", "A002 SELECT INBOX")).anySatisfy(
                    l -> assertThat(l).startsWith("A002 OK [READ-WRITE]"));
        }

        @Override
        public void close() {
            session.close();
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // Close the client side too: the session closes only the transport it
            // owns, and the client's async delivery thread would otherwise leak
            // for the life of the JVM (one per test in this class).
            client.close();
        }
    }

    private Rig rig() {
        return new Rig(null);
    }

    // --- Greeting & any-state commands ---

    @Test void greetingAdvertisesCapabilities() {
        try (var rig = rig()) {
            assertThat(rig.greeting).startsWith("* OK [CAPABILITY " + GREETING_CAPS);
        }
    }

    @Test void capabilityCommand() {
        try (var rig = rig()) {
            var lines = rig.exchange("A001", "A001 CAPABILITY");
            assertThat(lines).contains("A001 OK CAPABILITY completed");
            assertThat(lines.get(0)).startsWith("* CAPABILITY " + GREETING_CAPS);
        }
    }

    @Test void noopCommand() {
        try (var rig = rig()) {
            assertThat(rig.exchange("A001", "A001 NOOP")).contains("A001 OK NOOP completed");
        }
    }

    @Test void starttlsRejectedInPlaintextMode() {
        try (var rig = rig()) {
            assertThat(rig.exchange("A001", "A001 STARTTLS"))
                    .contains("A001 BAD STARTTLS not supported in plaintext mode");
        }
    }

    @Test void unknownCommandRejected() {
        try (var rig = rig()) {
            assertThat(rig.exchange("A001", "A001 FOOBAR")).contains("A001 BAD Unknown command: FOOBAR");
        }
    }

    @Test void malformedCommandLineRejected() {
        try (var rig = rig()) {
            rig.out.println("A001"); // no command part
            assertThat(rig.readLine()).isEqualTo("* BAD Invalid command");
        }
    }

    @Test void bareUidRejected() {
        try (var rig = rig()) {
            // In NOT_AUTHENTICATED the state gate fires first (UID requires SELECTED);
            // with a selection the bare UID reaches the dispatch arm.
            rig.selectInbox();
            assertThat(rig.exchange("A003", "A003 UID")).contains("A003 BAD UID requires a sub-command");
        }
    }

    @Test void uidSubcommandWithoutSpaceReachesSubHandler() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of());
            var lines = rig.exchange("A003", "A003 UID SEARCH"); // args = "SEARCH", no inner space
            assertThat(lines).contains("* SEARCH 1", "A003 OK UID SEARCH completed");
        }
    }

    @Test void commandInWrongStateRejected() {
        try (var rig = rig()) {
            // SELECT requires AUTHENTICATED; we are NOT_AUTHENTICATED.
            assertThat(rig.exchange("A001", "A001 SELECT INBOX"))
                    .contains("A001 BAD Command not allowed in current state");
        }
    }

    // --- LOGIN / AUTHENTICATE ---

    @Test void loginWithQuotedArgs() {
        try (var rig = rig()) {
            var lines = rig.exchange("A001", "A001 LOGIN \"user\" \"pass\"");
            assertThat(lines).anySatisfy(l -> assertThat(l).startsWith("A001 OK [CAPABILITY"));
            assertThat(rig.session.authenticatedUser()).isEqualTo("user");
            assertThat(rig.session.state()).isEqualTo(ImapState.AUTHENTICATED);
        }
    }

    @Test void loginFailureReportsAuthFailed() {
        try (var rig = rig()) {
            assertThat(rig.exchange("A001", "A001 LOGIN user wrongpass"))
                    .contains("A001 NO [AUTHENTICATIONFAILED] Invalid credentials");
            assertThat(rig.session.authenticatedUser()).isNull();
        }
    }

    @Test void loginMissingPasswordRejected() {
        try (var rig = rig()) {
            assertThat(rig.exchange("A001", "A001 LOGIN user"))
                    .contains("A001 BAD LOGIN requires username and password");
        }
    }

    @Test void authenticatePlainRespondsContinuationThenNo() {
        try (var rig = rig()) {
            var lines = rig.exchange("A001", "A001 AUTHENTICATE PLAIN");
            assertThat(lines).contains("+ ", "A001 NO AUTHENTICATE not fully implemented");
        }
    }

    @Test void authenticateUnsupportedMechanism() {
        try (var rig = rig()) {
            assertThat(rig.exchange("A001", "A001 AUTHENTICATE XOAUTH2"))
                    .contains("A001 NO Unsupported mechanism");
        }
    }

    // --- SELECT / EXAMINE ---

    @Test void selectInboxReportsMailboxState() {
        try (var rig = rig()) {
            rig.login();
            rig.appendMessage("INBOX", "m1", Set.of("\\Seen"));
            rig.appendMessage("INBOX", "m2", Set.of());
            var lines = rig.exchange("A002", "A002 SELECT INBOX");
            assertThat(lines)
                    .contains("* 2 EXISTS", "* 0 RECENT")
                    .anySatisfy(l -> assertThat(l).startsWith("* OK [UIDVALIDITY "))
                    .anySatisfy(l -> assertThat(l).startsWith("* OK [UIDNEXT "))
                    .anySatisfy(l -> assertThat(l).startsWith("* FLAGS (\\Answered"))
                    .anySatisfy(l -> assertThat(l).startsWith("* OK [PERMANENTFLAGS"))
                    .anySatisfy(l -> assertThat(l).startsWith("* OK [UNSEEN 2]"))
                    .anySatisfy(l -> assertThat(l).startsWith("* OK [HIGHESTMODSEQ "))
                    .contains("A002 OK [READ-WRITE] SELECT completed");
            assertThat(rig.session.state()).isEqualTo(ImapState.SELECTED);
            assertThat(rig.session.selectedMailbox().name()).isEqualTo("INBOX");
            assertThat(rig.session.transport()).isNotNull();
            assertThat(rig.session.isRunning()).isTrue();
        }
    }

    @Test void examineSelectsReadOnly() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A002", "A002 EXAMINE INBOX"))
                    .contains("A002 OK [READ-ONLY] EXAMINE completed");
        }
    }

    @Test void selectNonexistentMailbox() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A002", "A002 SELECT Nope"))
                    .contains("A002 NO [NONEXISTENT] Mailbox does not exist");
        }
    }

    // --- Mailbox management ---

    @Test void createMailbox() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A002", "A002 CREATE Archive")).contains("A002 OK CREATE completed");
            // Duplicate create fails.
            assertThat(rig.exchange("A003", "A003 CREATE Archive")).anySatisfy(
                    l -> assertThat(l).startsWith("A003 NO CREATE failed:"));
        }
    }

    @Test void deleteMailbox() {
        try (var rig = rig()) {
            rig.login();
            rig.exchange("A002", "A002 CREATE Archive");
            assertThat(rig.exchange("A003", "A003 DELETE Archive")).contains("A003 OK DELETE completed");
            assertThat(rig.exchange("A004", "A004 DELETE Archive")).contains("A004 NO DELETE failed");
        }
    }

    @Test void renameMailbox() {
        try (var rig = rig()) {
            rig.login();
            rig.exchange("A002", "A002 CREATE Archive");
            assertThat(rig.exchange("A003", "A003 RENAME Archive Archive2")).contains("A003 OK RENAME completed");
            assertThat(rig.exchange("A004", "A004 RENAME Archive X")).contains("A004 NO RENAME failed");
            assertThat(rig.exchange("A005", "A005 RENAME Archive")).contains("A005 BAD RENAME requires old and new names");
        }
    }

    @Test void subscribeUnsubscribe() {
        try (var rig = rig()) {
            rig.login();
            rig.exchange("A002", "A002 CREATE Archive");
            assertThat(rig.exchange("A003", "A003 SUBSCRIBE Archive")).contains("A003 OK SUBSCRIBE completed");
            // LIST reflects the subscription (names without specials are unquoted).
            assertThat(rig.exchange("A004", "A004 LIST \"\" \"*\"")).contains(
                    "* LIST (\\Subscribed) \"/\" Archive");
            assertThat(rig.exchange("A005", "A005 UNSUBSCRIBE Archive")).contains("A005 OK UNSUBSCRIBE completed");
            assertThat(rig.exchange("A006", "A006 SUBSCRIBE Nope")).contains("A006 NO Mailbox does not exist");
            assertThat(rig.exchange("A007", "A007 UNSUBSCRIBE Nope")).contains("A007 NO Mailbox does not exist");
        }
    }

    @Test void listMailboxes() {
        try (var rig = rig()) {
            rig.login();
            rig.exchange("A002", "A002 CREATE Archive");
            var lines = rig.exchange("A003", "A003 LIST \"\" \"*\"");
            assertThat(lines).contains("* LIST () \"/\" INBOX", "* LIST () \"/\" Archive");
        }
    }

    @Test void listEmptyPatternReturnsDelimiterOnly() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A003", "A003 LIST \"\" \"\""))
                    .contains("* LIST (\\Noselect) \"/\" \"\"", "A003 OK LIST completed");
        }
    }

    @Test void namespaceCommand() {
        try (var rig = rig()) {
            rig.login();
            var lines = rig.exchange("A002", "A002 NAMESPACE");
            assertThat(lines).anySatisfy(l -> assertThat(l).startsWith("* NAMESPACE "));
            assertThat(lines).contains("A002 OK NAMESPACE completed");
        }
    }

    // --- STATUS ---

    @Test void statusAllItems() {
        try (var rig = rig()) {
            rig.login();
            rig.appendMessage("INBOX", "m1", Set.of("\\Seen"));
            var lines = rig.exchange("A002",
                    "A002 STATUS INBOX (MESSAGES RECENT UIDNEXT UIDVALIDITY UNSEEN HIGHESTMODSEQ)");
            assertThat(lines)
                    .anySatisfy(l -> assertThat(l)
                            .startsWith("* STATUS INBOX (MESSAGES 1 RECENT 0 UIDNEXT 2 ")
                            .contains("UNSEEN 0").contains("HIGHESTMODSEQ 1"))
                    .contains("A002 OK STATUS completed");
        }
    }

    @Test void statusUnknownItemRendersZero() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A002", "A002 STATUS INBOX (MESSAGES BOGUS)"))
                    .anySatisfy(l -> assertThat(l).contains("BOGUS 0"));
        }
    }

    @Test void statusNegativePaths() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A002", "A002 STATUS Nope (MESSAGES)"))
                    .contains("A002 NO [NONEXISTENT] Mailbox does not exist");
            assertThat(rig.exchange("A003", "A003 STATUS INBOX"))
                    .contains("A003 BAD STATUS requires mailbox and status items");
        }
    }

    // --- APPEND (literal path over the single reader) ---

    @Test void appendWithFlags() {
        try (var rig = rig()) {
            rig.login();
            rig.out.println("A002 APPEND INBOX (\\Flagged) {5}");
            rig.out.println("hello");
            var lines = new ArrayList<String>();
            while (true) {
                String line = rig.readLine();
                lines.add(line);
                if (line.startsWith("A002 ")) break;
            }
            assertThat(lines).contains("+ Ready for literal data");
            assertThat(lines).anySatisfy(l -> assertThat(l).startsWith("A002 OK [APPENDUID "));
            var inbox = rig.store.getMailbox("INBOX");
            assertThat(inbox.messageCount()).isEqualTo(1);
            assertThat(inbox.getMessage(1L).hasFlag("\\Flagged")).isTrue();
        }
    }

    @Test void appendWithoutFlags() {
        try (var rig = rig()) {
            rig.login();
            rig.out.println("A002 APPEND INBOX {4}");
            rig.out.println("body");
            String line = rig.readLine();
            // First line is the continuation, the second the tagged response.
            assertThat(line).isEqualTo("+ Ready for literal data");
            assertThat(rig.readLine()).startsWith("A002 OK [APPENDUID ");
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isEqualTo(1);
        }
    }

    @Test void appendNonSyncLiteralSkipsContinuation() {
        try (var rig = rig()) {
            rig.login();
            rig.out.println("A002 APPEND INBOX {5+}");
            rig.out.println("hello");
            String line = rig.readLine();
            assertThat(line).startsWith("A002 OK [APPENDUID ");
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isEqualTo(1);
        }
    }

    @Test void appendToNonexistentMailbox() {
        try (var rig = rig()) {
            rig.login();
            rig.out.println("A002 APPEND Nope {4}");
            rig.out.println("body");
            assertThat(rig.readLine()).isEqualTo("A002 NO [TRYCREATE] Mailbox does not exist");
        }
    }

    @Test void appendWithoutLiteralRejected() {
        try (var rig = rig()) {
            rig.login();
            assertThat(rig.exchange("A002", "A002 APPEND INBOX"))
                    .contains("A002 BAD APPEND requires message literal");
        }
    }

    // --- IDLE ---

    @Test void idleReceivesPushAndTerminatesOnDone() throws Exception {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.out.println("A003 IDLE");
            assertThat(rig.readLine()).isEqualTo("+ idling");
            // The session registers a listener only after sending the continuation.
            rig.awaitState(() -> rig.notifier.listenerCount("INBOX") > 0, 5000);

            rig.notifier.notifyExists("INBOX", 3);
            assertThat(rig.readLine()).isEqualTo("* 3 EXISTS");

            rig.out.println("DONE");
            assertThat(rig.readLine()).isEqualTo("A003 OK IDLE terminated");
            // The session survived the IDLE exchange.
            assertThat(rig.session.isRunning()).isTrue();
            assertThat(rig.exchange("A004", "A004 NOOP")).contains("A004 OK NOOP completed");
        }
    }

    // --- FETCH ---

    @Test void fetchMacros() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "From: a@x\nSubject: Hi\n\nBody", Set.of("\\Flagged"));
            var all = rig.exchange("A003", "A003 FETCH 1 ALL");
            assertThat(all).anySatisfy(l -> assertThat(l)
                    .startsWith("* 1 FETCH (FLAGS (\\Flagged) ").contains("ENVELOPE").contains("RFC822.SIZE"));
            var fast = rig.exchange("A004", "A004 FETCH 1 FAST");
            assertThat(fast).anySatisfy(l -> assertThat(l)
                    .startsWith("* 1 FETCH (").contains("RFC822.SIZE").doesNotContain("ENVELOPE"));
            var full = rig.exchange("A005", "A005 FETCH 1 FULL");
            assertThat(full).anySatisfy(l -> assertThat(l).contains("ENVELOPE").contains("BODY"));
        }
    }

    @Test void fetchParenthesizedItems() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of());
            var lines = rig.exchange("A003", "A003 FETCH 1 (RFC822.SIZE UID)");
            assertThat(lines).anySatisfy(l -> assertThat(l).startsWith("* 1 FETCH (RFC822.SIZE ").contains("UID 1"));
        }
    }

    @Test void fetchNegativePaths() {
        try (var rig = rig()) {
            rig.login();
            // Without a selection the RFC 9051 state gate rejects FETCH (SELECTED).
            assertThat(rig.exchange("A002", "A002 FETCH 1 (FLAGS)"))
                    .contains("A002 BAD Command not allowed in current state");
            rig.exchange("A003", "A003 SELECT INBOX");
            assertThat(rig.exchange("A004", "A004 FETCH 1"))
                    .contains("A004 BAD FETCH requires sequence set and data items");
        }
    }

    @Test void uidFetchAddsUidItem() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of("\\Seen"));
            var lines = rig.exchange("A003", "A003 UID FETCH 1 (FLAGS)");
            assertThat(lines).anySatisfy(l -> assertThat(l)
                    .startsWith("* 1 FETCH (FLAGS (\\Seen) ").contains("UID 1"));
            assertThat(lines).contains("A003 OK UID FETCH completed");
        }
    }

    // --- STORE ---

    @Test void storeAddRemoveSet() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of());
            assertThat(rig.exchange("A003", "A003 STORE 1 +FLAGS (\\Flagged)"))
                    .anySatisfy(l -> assertThat(l).isEqualTo("* 1 FETCH (FLAGS (\\Flagged))"));
            assertThat(rig.exchange("A004", "A004 STORE 1 -FLAGS (\\Flagged)"))
                    .anySatisfy(l -> assertThat(l).isEqualTo("* 1 FETCH (FLAGS ())"));
            assertThat(rig.exchange("A005", "A005 STORE 1 FLAGS (\\Seen)"))
                    .anySatisfy(l -> assertThat(l).isEqualTo("* 1 FETCH (FLAGS (\\Seen))"));
            assertThat(rig.exchange("A006", "A006 UID STORE 1 FLAGS (\\Seen \\Flagged)"))
                    .anySatisfy(l -> assertThat(l).isEqualTo("* 1 FETCH (FLAGS (\\Flagged \\Seen))"));
        }
    }

    @Test void storeSilentSuppressesUntagged() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of());
            var lines = rig.exchange("A003", "A003 STORE 1 +FLAGS.SILENT (\\Flagged)");
            assertThat(lines).doesNotContain("* 1 FETCH (FLAGS (\\Flagged))");
            assertThat(lines).contains("A003 OK STORE completed");
        }
    }

    @Test void storeNegativePaths() {
        try (var rig = rig()) {
            rig.login();
            // Without a selection the state gate rejects STORE (SELECTED).
            assertThat(rig.exchange("A002", "A002 STORE 1 +FLAGS (\\Seen)"))
                    .contains("A002 BAD Command not allowed in current state");
            rig.exchange("A003", "A003 EXAMINE INBOX");
            assertThat(rig.exchange("A004", "A004 STORE 1 +FLAGS (\\Seen)"))
                    .contains("A004 NO Read-only");
            rig.exchange("A005", "A005 SELECT INBOX");
            assertThat(rig.exchange("A006", "A006 STORE 1 +FLAGS"))
                    .contains("A006 BAD STORE requires sequence set, data item, and flags");
        }
    }

    // --- COPY / MOVE ---

    @Test void copyMessage() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.store.createMailbox("Archive");
            rig.appendMessage("INBOX", "x", Set.of());
            assertThat(rig.exchange("A003", "A003 COPY 1 Archive")).contains("A003 OK COPY completed");
            assertThat(rig.store.getMailbox("Archive").messageCount()).isEqualTo(1);
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isEqualTo(1);
            assertThat(rig.exchange("A004", "A004 COPY 1 Nowhere"))
                    .contains("A004 NO [TRYCREATE] Target mailbox does not exist");
            assertThat(rig.exchange("A005", "A005 COPY 1"))
                    .contains("A005 BAD COPY requires sequence set and mailbox name");
            assertThat(rig.exchange("A006", "A006 UID COPY 1 Archive")).contains("A006 OK UID COPY completed");
        }
    }

    @Test void copyWithoutSelection() {
        try (var rig = rig()) {
            rig.login();
            // Without a selection the state gate rejects COPY (SELECTED).
            assertThat(rig.exchange("A002", "A002 COPY 1 Archive"))
                    .contains("A002 BAD Command not allowed in current state");
        }
    }

    @Test void moveMessage() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.store.createMailbox("Archive");
            rig.appendMessage("INBOX", "x", Set.of());
            var lines = rig.exchange("A003", "A003 MOVE 1 Archive");
            assertThat(lines).contains("* 1 EXPUNGE", "A003 OK MOVE completed");
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isZero();
            assertThat(rig.store.getMailbox("Archive").messageCount()).isEqualTo(1);
            assertThat(rig.exchange("A004", "A004 MOVE 1 Nowhere"))
                    .contains("A004 NO [TRYCREATE] Target mailbox does not exist");
            assertThat(rig.exchange("A005", "A005 MOVE 1"))
                    .contains("A005 BAD MOVE requires sequence set and mailbox name");
            assertThat(rig.exchange("A006", "A006 UID MOVE 1 Archive")).contains("A006 OK UID MOVE completed");
        }
    }

    @Test void moveReadOnlyRejected() {
        try (var rig = rig()) {
            rig.login();
            rig.store.createMailbox("Archive");
            rig.exchange("A002", "A002 EXAMINE INBOX");
            assertThat(rig.exchange("A003", "A003 MOVE 1 Archive")).contains("A003 NO Read-only");
        }
    }

    // --- SEARCH ---

    private void seedSearchMessages(Rig rig) {
        rig.appendMessage("INBOX",
                "From: alice@example.com\nTo: bob@example.com\nSubject: Hello world\n\nBody one",
                Set.of("\\Seen", "\\Flagged", "\\Recent"));
        rig.appendMessage("INBOX",
                "From: carol@example.com\nTo: dave@example.com\nSubject: Goodbye\n\nBody two",
                Set.of("\\Recent"));
    }

    @Test void searchFlagCriteria() {
        try (var rig = rig()) {
            rig.selectInbox();
            seedSearchMessages(rig);
            var cases = new String[][]{
                    {"SEEN", "1"}, {"UNSEEN", "2"},
                    {"ANSWERED", ""}, {"UNANSWERED", "1 2"},
                    {"FLAGGED", "1"}, {"UNFLAGGED", "2"},
                    {"DELETED", ""}, {"UNDELETED", "1 2"},
                    {"DRAFT", ""}, {"UNDRAFT", "1 2"},
                    {"NEW", "2"}, {"OLD", ""}, {"RECENT", "1 2"},
            };
            for (var c : cases) {
                var lines = rig.exchange("T", "T SEARCH " + c[0]);
                assertThat(lines).as(c[0]).anySatisfy(l -> assertThat(l)
                        .as(c[0])
                        .isEqualTo("* SEARCH" + (c[1].isEmpty() ? "" : " " + c[1])));
            }
        }
    }

    @Test void searchAddressAndSubjectCriteria() {
        try (var rig = rig()) {
            rig.selectInbox();
            seedSearchMessages(rig);
            assertThat(rig.exchange("T", "T SEARCH SUBJECT \"hello\"")).contains("* SEARCH 1");
            assertThat(rig.exchange("T", "T SEARCH FROM \"alice@example.com\"")).contains("* SEARCH 1");
            assertThat(rig.exchange("T", "T SEARCH TO \"dave@example.com\"")).contains("* SEARCH 2");
        }
    }

    @Test void searchSizeCriteria() {
        try (var rig = rig()) {
            rig.selectInbox();
            seedSearchMessages(rig);
            assertThat(rig.exchange("T", "T SEARCH LARGER 10")).contains("* SEARCH 1 2");
            assertThat(rig.exchange("T", "T SEARCH SMALLER 100")).contains("* SEARCH 1 2");
            assertThat(rig.exchange("T", "T SEARCH LARGER 10000")).contains("* SEARCH");
        }
    }

    @Test void searchCompositeCriteria() {
        try (var rig = rig()) {
            rig.selectInbox();
            seedSearchMessages(rig);
            // OR / NOT / AND (multi-criterion) combinations. The session's ad-hoc
            // tokenizer builds AND(SEEN, OR(UNSEEN, FLAGGED)) for the third line
            // (RFC 9051's ABNF would parse OR as lowest precedence — a documented
            // deviation, asserted as implemented).
            assertThat(rig.exchange("T", "T SEARCH OR SEEN UNSEEN")).contains("* SEARCH 1 2");
            assertThat(rig.exchange("T", "T SEARCH NOT SEEN")).contains("* SEARCH 2");
            assertThat(rig.exchange("T", "T SEARCH SEEN OR UNSEEN FLAGGED")).contains("* SEARCH 1");
            // Trailing operators with no operands are skipped.
            assertThat(rig.exchange("T", "T SEARCH OR")).contains("* SEARCH 1 2");
            assertThat(rig.exchange("T", "T SEARCH NOT")).contains("* SEARCH 1 2");
        }
    }

    @Test void searchUidModeReturnsUids() {
        try (var rig = rig()) {
            rig.selectInbox();
            seedSearchMessages(rig);
            assertThat(rig.exchange("A003", "A003 UID SEARCH ALL"))
                    .contains("* SEARCH 1 2", "A003 OK UID SEARCH completed");
        }
    }

    @Test void searchNoMailboxRejected() {
        try (var rig = rig()) {
            rig.login();
            // Without a selection the state gate rejects SEARCH (SELECTED).
            assertThat(rig.exchange("A002", "A002 SEARCH ALL"))
                    .contains("A002 BAD Command not allowed in current state");
        }
    }

    @Test void searchParseErrorSurfacesAsInternalError() {
        try (var rig = rig()) {
            rig.selectInbox();
            assertThat(rig.exchange("A002", "A002 SEARCH LARGER abc"))
                    .contains("A002 BAD Internal server error");
        }
    }

    // --- SORT / THREAD ---

    @Test void sortAllKeys() {
        try (var rig = rig()) {
            rig.selectInbox();
            var t0 = Instant.parse("2026-06-01T00:00:00Z");
            rig.appendMessage("INBOX",
                    "Date: Mon, 01 Jun 2026 00:00:00 +0000\nFrom: a@example.com\nTo: t1@example.com\nCc: c1@example.com\nSubject: B\n\nb",
                    Set.of(), t0);
            rig.appendMessage("INBOX",
                    "Date: Tue, 02 Jun 2026 00:00:00 +0000\nFrom: b@example.com\nTo: t2@example.com\nCc: c2@example.com\nSubject: A\n\naaaa",
                    Set.of(), t0.plusSeconds(60));
            // Each comparator key, in both directions where the order flips.
            assertThat(rig.exchange("K", "K SORT (TO) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (FROM) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (CC) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (DATE) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (ARRIVAL) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (SIZE) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (SUBJECT) UTF-8 ALL")).contains("* SORT 2 1");
            // REVERSE flips the order; unknown keys are skipped.
            assertThat(rig.exchange("K", "K SORT (REVERSE SUBJECT) UTF-8 ALL")).contains("* SORT 1 2");
            assertThat(rig.exchange("K", "K SORT (BOGUS SUBJECT) UTF-8 ALL")).contains("* SORT 2 1");
            // No trailing search criteria defaults to ALL.
            assertThat(rig.exchange("K", "K SORT (SUBJECT) UTF-8")).contains("* SORT 2 1");
        }
    }

    @Test void sortNegativePaths() {
        try (var rig = rig()) {
            rig.login();
            // Without a selection the state gate rejects SORT (SELECTED).
            assertThat(rig.exchange("A002", "A002 SORT (SUBJECT) UTF-8 ALL"))
                    .contains("A002 BAD Command not allowed in current state");
            rig.exchange("A003", "A003 SELECT INBOX");
            assertThat(rig.exchange("A004", "A004 SORT SUBJECT")).contains("A004 BAD SORT requires sort criteria");
        }
    }

    @Test void threadGroupsBySubject() {
        try (var rig = rig()) {
            rig.selectInbox();
            var t0 = Instant.parse("2026-06-01T00:00:00Z");
            // Re: / Fwd: / FW: / [list] prefixes all collapse to the same base subject.
            rig.appendMessage("INBOX", "Subject: [list] Hello world\n\na", Set.of(), t0);
            rig.appendMessage("INBOX", "Subject: Fwd: Hello world\n\nb", Set.of(), t0.plusSeconds(30));
            rig.appendMessage("INBOX", "Subject: FW: Hello world\n\nc", Set.of(), t0.plusSeconds(60));
            var lines = rig.exchange("A003", "A003 THREAD ORDEREDSUBJECT UTF-8 ALL");
            // One thread, ordered by internal date within the group.
            assertThat(lines).contains("* THREAD (1 2 3)", "A003 OK THREAD completed");
        }
    }

    @Test void threadByReferences() {
        try (var rig = rig()) {
            rig.selectInbox();
            var t0 = Instant.parse("2026-06-01T00:00:00Z");
            rig.appendMessage("INBOX",
                    "Message-ID: <m1@example.com>\nSubject: Hello\n\na", Set.of(), t0);
            rig.appendMessage("INBOX",
                    "Message-ID: <m2@example.com>\nIn-Reply-To: <m1@example.com>\nSubject: Re: Hello\n\nb",
                    Set.of(), t0.plusSeconds(30));
            // The reply chains onto the root message; the 2-arg form defaults the search to ALL.
            assertThat(rig.exchange("A003", "A003 THREAD REFERENCES UTF-8")).contains("* THREAD (1 2)");
        }
    }

    @Test void threadNegativePaths() {
        try (var rig = rig()) {
            rig.login();
            // Without a selection the state gate rejects THREAD (SELECTED).
            assertThat(rig.exchange("A002", "A002 THREAD ORDEREDSUBJECT UTF-8 ALL"))
                    .contains("A002 BAD Command not allowed in current state");
            rig.exchange("A003", "A003 SELECT INBOX");
            assertThat(rig.exchange("A004", "A004 THREAD BOGUS UTF-8 ALL"))
                    .contains("A004 BAD Unknown thread algorithm: BOGUS");
            assertThat(rig.exchange("A005", "A005 THREAD ORDEREDSUBJECT"))
                    .contains("A005 BAD THREAD requires algorithm and charset");
        }
    }

    // --- EXPUNGE / CLOSE / UNSELECT / LOGOUT ---

    @Test void expungeRemovesDeletedMessages() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of());
            rig.exchange("A003", "A003 STORE 1 FLAGS (\\Deleted)");
            var lines = rig.exchange("A004", "A004 EXPUNGE");
            assertThat(lines).contains("* 1 EXPUNGE", "A004 OK EXPUNGE completed");
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isZero();
        }
    }

    @Test void expungeReadOnlyRejected() {
        try (var rig = rig()) {
            rig.login();
            rig.exchange("A002", "A002 EXAMINE INBOX");
            assertThat(rig.exchange("A003", "A003 EXPUNGE")).contains("A003 NO Read-only");
        }
    }

    @Test void closeExpungesAndDeselects() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of("\\Deleted"));
            assertThat(rig.exchange("A003", "A003 CLOSE")).contains("A003 OK CLOSE completed");
            assertThat(rig.session.state()).isEqualTo(ImapState.AUTHENTICATED);
            assertThat(rig.session.selectedMailbox()).isNull();
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isZero();
        }
    }

    @Test void unselectDeselectsWithoutExpunge() {
        try (var rig = rig()) {
            rig.selectInbox();
            rig.appendMessage("INBOX", "x", Set.of("\\Deleted"));
            assertThat(rig.exchange("A003", "A003 UNSELECT")).contains("A003 OK UNSELECT completed");
            assertThat(rig.session.state()).isEqualTo(ImapState.AUTHENTICATED);
            assertThat(rig.store.getMailbox("INBOX").messageCount()).isEqualTo(1);
        }
    }

    @Test void logoutTerminatesSessionAndFiresCallback() {
        var ended = new AtomicBoolean();
        try (var rig = new Rig(() -> ended.set(true))) {
            rig.login();
            var lines = rig.exchange("A002", "A002 LOGOUT");
            assertThat(lines).contains("* BYE IMAP4rev2 server logging out", "A002 OK LOGOUT completed");
            // The session closes its transport: the client side drains to EOF.
            assertThat(rig.readLine()).isNull();
            assertThat(rig.session.isRunning()).isFalse();
            assertThat(ended).isTrue();
        }
    }

    @Test void accessorsTrackSessionState() {
        try (var rig = rig()) {
            assertThat(rig.session.state()).isEqualTo(ImapState.NOT_AUTHENTICATED);
            assertThat(rig.session.authenticatedUser()).isNull();
            assertThat(rig.session.selectedMailbox()).isNull();
            rig.login();
            assertThat(rig.session.state()).isEqualTo(ImapState.AUTHENTICATED);
            rig.exchange("A002", "A002 SELECT INBOX");
            assertThat(rig.session.state()).isEqualTo(ImapState.SELECTED);
            assertThat(rig.session.selectedMailbox().name()).isEqualTo("INBOX");
        }
    }
}
