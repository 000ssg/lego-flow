package ssg.legoflow.acl.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ssg.legoflow.acl.model.AclDomain;
import ssg.legoflow.acl.model.AclRule;
import ssg.legoflow.acl.model.Role;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract tests for {@link PropertiesAclLoader} against the format documented in
 * its javadoc.
 */
class PropertiesAclLoaderTest {

    static final String FULL_PROPS = """
            domain.name=PropsTest
            domain.keySize=4096
            domain.validityYears=5

            roles=admin,user
            admin.permissions=*,read
            user.permissions=read

            groups=admins
            admins.roles=admin
            admins.members=admin

            acls=admin-all,user-open
            admin-all.uri=**
            admin-all.control=ALLOW
            admin-all.accessLevel=ALL
            admin-all.roles=admin
            user-open.uri=/open/**
            user-open.accessLevel=READ
            user-open.roles=user

            users=admin,reader
            admin.password=admin
            admin.roles=admin
            admin.groups=admins
            reader.password=read
            reader.roles=user
            """;

    private static AclDomain load(String props) throws Exception {
        return PropertiesAclLoader.load(new ByteArrayInputStream(props.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void fullDocumentParses() throws Exception {
        var domain = load(FULL_PROPS);

        assertThat(domain.name()).isEqualTo("PropsTest");

        assertThat(domain.roles()).hasSize(2);
        assertThat(domain.role("admin").get().permissions()).isEqualTo(Set.of("*", "read"));
        assertThat(domain.role("user").get().permissions()).isEqualTo(Set.of("read"));

        var admins = domain.group("admins").get();
        assertThat(admins.explicitRoles()).extracting(Role::name).containsExactly("admin");
        assertThat(admins.members()).extracting(u -> u.username()).containsExactly("admin");

        assertThat(domain.aclRules()).hasSize(2);
        var adminAll = domain.aclRule("admin-all").get();
        assertThat(adminAll.uri()).isEqualTo("**");
        assertThat(adminAll.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(adminAll.accessLevel()).isEqualTo(AclRule.AccessLevel.ALL);
        assertThat(adminAll.roles()).extracting(r -> r.name()).containsExactly("admin");
        // control omitted on user-open -> default ALLOW
        assertThat(domain.aclRule("user-open").get().control()).isEqualTo(AclRule.Control.ALLOW);

        assertThat(domain.users()).hasSize(2);
        var admin = domain.user("admin").get();
        assertThat(admin.checkPassword("admin")).isTrue();
        assertThat(admin.checkPassword("wrong")).isFalse();
        assertThat(admin.groups()).extracting(g -> g.name()).containsExactly("admins");
        var reader = domain.user("reader").get();
        assertThat(reader.explicitRoles()).extracting(r -> r.name()).containsExactly("user");
        // groups omitted on reader -> none
        assertThat(reader.groups()).isEmpty();

        // End-to-end: group-inherited role grants the ALLOW/ALL rule
        assertThat(domain.isAllowed(admin, "/anything", AclRule.AccessLevel.WRITE)).isTrue();
        assertThat(domain.isAllowed(reader, "/open/x", AclRule.AccessLevel.READ)).isTrue();
        assertThat(domain.isAllowed(reader, "/other", AclRule.AccessLevel.READ)).isFalse();
    }

    @Test void defaultsAppliedForMissingOptionalFields() throws Exception {
        var domain = load("""
                domain.name=PropsMin
                acls=bare
                bare.uri=/x
                """);
        // keySize/validityYears/withCerts absent -> builder defaults, no failure
        assertThat(domain.name()).isEqualTo("PropsMin");
        var bare = domain.aclRule("bare").get();
        assertThat(bare.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(bare.accessLevel()).isEqualTo(AclRule.AccessLevel.READ);
        assertThat(bare.roles()).isEmpty();
        assertThat(domain.roles()).isEmpty();
        assertThat(domain.groups()).isEmpty();
        assertThat(domain.users()).isEmpty();
    }

    @Test void loadFromPropertiesObject() throws Exception {
        var props = new Properties();
        props.load(new StringReader(FULL_PROPS));
        var domain = PropertiesAclLoader.load(props);
        assertThat(domain.name()).isEqualTo("PropsTest");
        assertThat(domain.users()).hasSize(2);
    }

    @Test void missingDomainNameThrows() {
        assertThatThrownBy(() -> load("acls=x\nx.uri=/y\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain.name");
    }

    @Test void missingAclUriThrows() {
        assertThatThrownBy(() -> load("domain.name=X\nacls=bare\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bare.uri");
    }

    @Test void missingUserPasswordThrows() {
        assertThatThrownBy(() -> load("domain.name=X\nusers=bob\nbob.roles=\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bob.password");
    }

    @Test void withCertsGeneratesDomainAndUserCerts() throws Exception {
        var domain = load("""
                domain.name=CertProps
                domain.withCerts=true
                users=alice
                alice.password=a
                """);
        // CA + one signed cert per user
        assertThat(domain.certificates()).hasSize(2);
        assertThat(domain.user("alice").get().certificates()).hasSize(1);
    }

    @Test void loadFileAndLoadPath(@TempDir Path dir) throws Exception {
        var file = dir.resolve("acl.properties");
        Files.writeString(file, FULL_PROPS);

        assertThat(PropertiesAclLoader.loadFile(file.toFile()).name()).isEqualTo("PropsTest");
        assertThat(PropertiesAclLoader.loadPath(file).users()).hasSize(2);
    }
}
