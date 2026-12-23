package ssg.legoflow.interop.snmp;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.client.SnmpManager;
import ssg.legoflow.network.snmp.client.SnmpReportException;
import ssg.legoflow.network.snmp.client.service.SnmpManagerService;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.*;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.user.ServiceUser;
import ssg.legoflow.service.manager.SelectableChannelManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Interoperability test: Lego Flow SNMP managers ↔ net-snmp agent.
 *
 * <p>Reference stack: the {@code snmpd} container (debian net-snmp 5.9.x,
 * built from {@code docker/snmpd}) answers UDP 161 with a pinned config
 * (v2c community {@code public}; v3 user {@code interopuser} —
 * SHA-1 + AES-128 authPriv, {@code authpass}/{@code privpass}).
 *
 * <p>Covered directions:
 * <ul>
 *   <li><b>v2c</b> (socket branch, {@link SnmpManager}): GET, GETNEXT
 *       (MIB walk step), error PDU for an absent OID;</li>
 *   <li><b>v3</b> (service branch, {@link SnmpManagerService}): the full
 *       RFC 3414 §4 bootstrap — a noAuthNoPriv probe elicits the agent's
 *       engine ID/boots/time (net-snmp answers with a REPORT PDU,
 *       usmStatsUnknownEngineIDs, carrying them in its USM parameters),
 *       keys are localized with it, then an authPriv GET (signed +
 *       AES-128-CFB encrypted scoped data) reads back the pinned values;
 *       a wrong auth passphrase is discarded by the agent and reported
 *       (REPORT, usmStatsWrongDigests) — the manager fails the operation
 *       with that evidence, never succeeds, never hangs.</li>
 * </ul>
 *
 * <p>Requires: docker compose -f interop-tests/docker-compose.infra.yml up -d
 *
 * <p>Configuration via system properties:
 *   interop.snmp.host (default: 127.0.0.1)
 *   interop.snmp.port (default: 161)
 */
@Tag("interop-infra")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(90)
class SnmpInteropTest {

    private final String host = System.getProperty("interop.snmp.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.snmp.port", "161"));

    // Must match docker/snmpd/snmpd.conf — the config is the reference
    // fixture, the test asserts against it.
    private static final String V3_USER = "interopuser";
    private static final String AUTH_PASS = "authpass";
    private static final String PRIV_PASS = "privpass";

    private DefaultServiceContext ctx;
    private SelectableChannelManager channelManager;
    private final AtomicInteger managerNames = new AtomicInteger();
    private SnmpManagerService v3manager;

    @BeforeAll
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        channelManager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", channelManager);
        channelManager.startEventLoop();
    }

    @AfterAll
    void stopRig() {
        if (channelManager != null) {
            channelManager.stopEventLoop();
            channelManager.close();
        }
    }

    @AfterEach
    void stopManagers() {
        if (v3manager != null) {
            try { v3manager.disconnect(ctx); } catch (Exception ignored) { }
            v3manager = null;
        }
    }

    private SnmpManagerService newV3Manager(long timeoutMs) throws Exception {
        var mgr = SnmpManagerService.builder(host, port)
                .name("interop-snmp-v3-" + managerNames.incrementAndGet())
                .usmEngine(new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C, (byte) managerNames.get()}))
                .timeoutMs(timeoutMs)
                .retries(1)
                .build();
        mgr.connect(ctx);
        return mgr;
    }

    // ── v2c (socket branch) ──

    @Test
    void testV2cGetReturnsPinnedValues() throws Exception {
        try (var manager = new SnmpManager(host, port, "public")) {
            SnmpPdu.Response response = manager.get(SnmpOids.SYS_NAME, SnmpOids.SYS_LOCATION);
            assertThat(response.errorStatus()).as("v2c GET must succeed").isEqualTo(0);
            assertThat(response.varBindList()).hasSize(2);

            var sysName = response.varBindList().get(0).value();
            assertThat(sysName).isInstanceOf(SnmpValue.OctetString.class);
            assertThat(((SnmpValue.OctetString) sysName).asString()).isEqualTo("interop-agent");

            var sysLocation = response.varBindList().get(1).value();
            assertThat(((SnmpValue.OctetString) sysLocation).asString()).isEqualTo("Interop Lab");
        }
    }

    @Test
    void testV2cGetNextWalksTheMib() throws Exception {
        try (var manager = new SnmpManager(host, port, "public")) {
            // getNext(sysDescr) must land on sysObjectID — the MIB order
            // .1.3.6.1.2.1.1.1 < .1.3.6.1.2.1.1.2.
            SnmpPdu.Response response = manager.getNext(SnmpOids.SYS_DESCR);
            assertThat(response.errorStatus()).isEqualTo(0);
            ObjectIdentifier next = response.varBindList().get(0).oid();
            assertThat(next).isEqualTo(SnmpOids.SYS_OBJECT_ID);
        }
    }

    @Test
    void testV2cAbsentOidIsNoSuchObject() throws Exception {
        try (var manager = new SnmpManager(host, port, "public")) {
            SnmpPdu.Response response =
                    manager.get(ObjectIdentifier.parse("1.3.6.1.4.1.99999.9.9.9.9"));
            // v2c semantics (RFC 1901 §4.1.2): a GET of an unknown object
            // answers noError with a noSuchObject VALUE in the varbind —
            // the status rides the value, not the errorStatus field
            // (errorStatus noSuchName (2) is the v1/SET channel; verified
            // live: the agent answers "No Such Object available on this
            // agent at this OID" with errorStatus 0).
            assertThat(response.errorStatus())
                    .as("v2c GET of an absent OID answers noError").isZero();
            assertThat(response.varBindList().get(0).value())
                    .isInstanceOf(SnmpValue.NoSuchObject.class);
        }
    }

    // ── v3 (service branch) ──

    /**
     * RFC 3414 §4 engine discovery: the noAuthNoPriv probe (engine ID not
     * yet known) is answered by net-snmp with a REPORT PDU
     * (usmStatsUnknownEngineIDs) carrying the authoritative engine
     * ID/boots/time in its USM security parameters — verified live
     * (capture) and in the reference source ({@code snmpv3_make_report}).
     * An agent that auto-registers unknown engine IDs would answer with a
     * normal Response instead; the engine identity rides the USM
     * parameters in BOTH shapes, so this reads it from whichever arrived
     * and arms the manager's remote engine.
     *
     * @return the discovered USM parameters (engine identity)
     */
    private UsmSecurityParameters discoverEngine(SnmpManagerService mgr) throws Exception {
        CountDownLatch observed = new CountDownLatch(1);
        AtomicReference<SnmpMessage> observedMsg = new AtomicReference<>();
        mgr.setResponseListener(msg -> {
            observedMsg.set(msg);
            observed.countDown();
        });

        mgr.setUser(UsmUser.noAuth(V3_USER), SecurityLevel.NO_AUTH_NO_PRIV);
        try {
            SnmpPdu.Response probe = mgr.get(SnmpOids.SYS_NAME);
            // Auto-registering agent: a normal noAuthNoPriv response.
            assertThat(probe.errorStatus()).as("noAuthNoPriv probe must succeed").isEqualTo(0);
            assertThat(((SnmpValue.OctetString) probe.varBindList().get(0).value()).asString())
                    .isEqualTo("interop-agent");
            assertThat(observed.await(10, TimeUnit.SECONDS))
                    .as("the probe response must be observed by the listener").isTrue();
            UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(
                    observedMsg.get().securityParams());
            assertThat(usm.engineId()).as("the agent must identify its engine").isNotEmpty();
            mgr.setRemoteEngine(usm.engineId(), usm.engineBoots(), usm.engineTime());
            return usm;
        } catch (ssg.legoflow.network.snmp.client.SnmpReportException e) {
            // net-snmp shape: the discovery report.
            assertThat(e.report().varBindList().get(0).oid())
                    .as("the discovery report must be the unknown-engine report (RFC 3414 §4)")
                    .isEqualTo(SnmpOids.USM_STATS_UNKNOWN_ENGINE_IDS);
            UsmSecurityParameters usm = e.usmParameters();
            assertThat(usm.engineId())
                    .as("the report must carry the authoritative engine ID").isNotEmpty();
            mgr.setRemoteEngine(usm.engineId(), usm.engineBoots(), usm.engineTime());
            return usm;
        }
    }

    @Test
    void testV3AuthPrivGetRoundTrip() throws Exception {
        v3manager = newV3Manager(5000);

        // Discover, then localize the keys with the discovered engine ID
        // (RFC 3414 A.2) and arm authPriv.
        UsmSecurityParameters usm = discoverEngine(v3manager);
        byte[] authKey = UsmKeyUtils.deriveLocalizedKey(AUTH_PASS, usm.engineId(),
                AuthProtocol.HMAC_SHA_96);
        byte[] privKey = UsmKeyUtils.deriveLocalizedKey(PRIV_PASS, usm.engineId(),
                AuthProtocol.HMAC_SHA_96);
        v3manager.setUser(new UsmUser(V3_USER, AuthProtocol.HMAC_SHA_96, authKey,
                PrivProtocol.AES_128_CFB, privKey), SecurityLevel.AUTH_PRIV);

        // authPriv GET: signed (HMAC-SHA-96) + AES-128-CFB encrypted scoped
        // data; the response comes back encrypted + signed and the manager
        // must verify + decrypt it (decodeSecureResponse).
        SnmpPdu.Response response =
                v3manager.get(SnmpOids.SYS_NAME, SnmpOids.SYS_CONTACT);
        assertThat(response.errorStatus())
                .as("authPriv GET must succeed against net-snmp").isEqualTo(0);
        assertThat(response.varBindList()).hasSize(2);
        assertThat(((SnmpValue.OctetString) response.varBindList().get(0).value()).asString())
                .isEqualTo("interop-agent");
        assertThat(((SnmpValue.OctetString) response.varBindList().get(1).value()).asString())
                .isEqualTo("interop@example.com");
    }

    @Test
    void testV3WrongAuthPassphraseIsRejected() throws Exception {
        SnmpManagerService mgr = newV3Manager(1500);
        v3manager = mgr;

        // Discover first (proves the agent answers), then arm authNoPriv
        // with a WRONG localized key. RFC 3414 §3.3: a failed
        // authentication check makes the agent discard the message — no
        // Response. net-snmp implements the discard and ADDITIONALLY
        // reports the reason: a REPORT PDU with usmStatsWrongDigests
        // (verified live — the request gets no Response, the manager must
        // fail with that evidence, never succeed, never hang).
        UsmSecurityParameters usm = discoverEngine(mgr);
        byte[] wrongAuthKey = UsmKeyUtils.deriveLocalizedKey("NOT-the-passphrase",
                usm.engineId(), AuthProtocol.HMAC_SHA_96);
        mgr.setUser(new UsmUser(V3_USER, AuthProtocol.HMAC_SHA_96, wrongAuthKey,
                PrivProtocol.NONE, new byte[0]), SecurityLevel.AUTH_NO_PRIV);

        assertThatThrownBy(() -> mgr.get(SnmpOids.SYS_NAME))
                .isInstanceOf(ssg.legoflow.network.snmp.client.SnmpReportException.class)
                .as("an unauthenticated request must be rejected, not answered")
                .hasMessageContaining("authentication failure (usmStatsWrongDigests)");
    }
}
