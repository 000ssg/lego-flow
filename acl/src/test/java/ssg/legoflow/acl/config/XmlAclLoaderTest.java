package ssg.legoflow.acl.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ssg.legoflow.acl.model.AclDomain;
import ssg.legoflow.acl.model.AclRule;
import ssg.legoflow.acl.model.Role;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract tests for {@link XmlAclLoader}. These pin the attribute values
 * character-for-character: the old {@code SimpleXmlParser.attr()} dropped the
 * first character of every attribute (an off-by-one in the space-preceded
 * branch), so assertions here are the regression guard for that fix.
 */
class XmlAclLoaderTest {

    static final String FULL_XML = """
            <acl>
              <domain name="XmlTest" keySize="2048" validityYears="10" withCerts="false">
                <role name="admin" permissions="*,read"/>
                <role name="user" permissions="read"/>
                <group name="admins" roles="admin" members="admin"/>
                <acl name="admin-all" uri="**" description="full control" control="ALLOW" accessLevel="ALL" roles="admin"/>
                <acl name="res-allow" uri="/res/**" control="ALLOW" accessLevel="READ" roles="user"/>
                <acl name="res-deny" uri="/res/**" control="DENY" accessLevel="READ" roles="user"/>
                <user name="admin" password="admin" roles="admin" groups="admins"/>
                <user name="reader" password="read" roles="user"/>
              </domain>
            </acl>
            """;

    private static AclDomain load(String xml) throws Exception {
        return XmlAclLoader.load(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void fullDocumentParses() throws Exception {
        var domain = load(FULL_XML);

        // Character-exact attribute values (the off-by-one regression)
        assertThat(domain.name()).isEqualTo("XmlTest");
        assertThat(domain.role("admin").orElseThrow().permissions()).isEqualTo(Set.of("*", "read"));
        assertThat(domain.role("user").orElseThrow().permissions()).isEqualTo(Set.of("read"));

        var admins = domain.group("admins").orElseThrow();
        assertThat(admins.explicitRoles()).extracting(Role::name).containsExactly("admin");
        assertThat(admins.members()).extracting(u -> u.username()).containsExactly("admin");

        assertThat(domain.aclRules()).hasSize(3);
        var adminAll = domain.aclRule("admin-all").orElseThrow();
        assertThat(adminAll.uri()).isEqualTo("**");
        assertThat(adminAll.description()).isEqualTo("full control");
        assertThat(adminAll.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(adminAll.accessLevel()).isEqualTo(AclRule.AccessLevel.ALL);
        assertThat(adminAll.roles()).extracting(r -> r.name()).containsExactly("admin");
        assertThat(domain.aclRule("res-deny").orElseThrow().control()).isEqualTo(AclRule.Control.DENY);

        assertThat(domain.users()).hasSize(2);
        var admin = domain.user("admin").orElseThrow();
        // a first-character-dropped password ("dmin") would fail this check
        assertThat(admin.checkPassword("admin")).isTrue();
        assertThat(admin.groups()).extracting(g -> g.name()).containsExactly("admins");
        var reader = domain.user("reader").orElseThrow();
        assertThat(reader.explicitRoles()).extracting(r -> r.name()).containsExactly("user");
        // groups attribute omitted on reader -> none
        assertThat(reader.groups()).isEmpty();

        // End-to-end: ALLOW/ALL grant, DENY precedence over ALLOW
        assertThat(domain.isAllowed(admin, "/anything", AclRule.AccessLevel.WRITE)).isTrue();
        assertThat(domain.isAllowed(reader, "/res/x", AclRule.AccessLevel.READ)).isFalse();
    }

    @Test void defaultsAppliedForMissingOptionalFields() throws Exception {
        var domain = load("""
                <config>
                  <domain name="XmlMin">
                    <role name="plain"/>
                    <acl name="bare" uri="/x"/>
                    <user name="solo" password="pw"/>
                  </domain>
                </config>
                """);
        // role without a permissions attribute -> empty permission set
        assertThat(domain.role("plain").orElseThrow().permissions()).isEmpty();
        // acl without control/accessLevel/description/roles -> ALLOW / READ / null / none
        var bare = domain.aclRule("bare").orElseThrow();
        assertThat(bare.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(bare.accessLevel()).isEqualTo(AclRule.AccessLevel.READ);
        assertThat(bare.description()).isNull();
        assertThat(bare.roles()).isEmpty();
        // user without roles/groups -> none
        var solo = domain.user("solo").orElseThrow();
        assertThat(solo.explicitRoles()).isEmpty();
        assertThat(solo.groups()).isEmpty();
        assertThat(solo.checkPassword("pw")).isTrue();
        // keySize/validityYears/withCerts absent -> builder defaults
        assertThat(domain.name()).isEqualTo("XmlMin");
    }

    @Test void withCertsTrueGeneratesCerts() throws Exception {
        var domain = load("""
                <config>
                  <domain name="CertXml" withCerts="true">
                    <user name="alice" password="a"/>
                  </domain>
                </config>
                """);
        // CA + one signed cert per user
        assertThat(domain.certificates()).hasSize(2);
        assertThat(domain.user("alice").orElseThrow().certificates()).hasSize(1);
    }

    @Test void loadFileAndPath(@TempDir Path dir) throws Exception {
        var file = dir.resolve("acl.xml");
        Files.writeString(file, FULL_XML);

        assertThat(XmlAclLoader.load(file.toFile()).name()).isEqualTo("XmlTest");
        var viaPath = XmlAclLoader.load(file);
        assertThat(viaPath.name()).isEqualTo("XmlTest");
        assertThat(viaPath.users()).hasSize(2);
    }
}
