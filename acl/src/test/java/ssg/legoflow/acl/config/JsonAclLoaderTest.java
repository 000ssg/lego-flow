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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract tests for {@link JsonAclLoader} against the schema documented in its
 * javadoc (nested objects, arrays of objects).
 */
class JsonAclLoaderTest {

    static final String FULL_CONFIG = """
            {
              "domain": { "name": "JsonTest", "keySize": 2048, "validityYears": 10, "withCerts": false },
              "roles": [
                { "name": "admin", "permissions": ["*", "read"] },
                { "name": "user", "permissions": ["read"] }
              ],
              "groups": [
                { "name": "admins", "roles": ["admin"], "members": ["admin"] }
              ],
              "acls": [
                { "name": "admin-all", "uri": "**", "description": "full control", "control": "ALLOW", "accessLevel": "ALL", "roles": ["admin"] },
                { "name": "user-open", "uri": "/open/**", "control": "ALLOW", "accessLevel": "READ", "roles": ["user"] },
                { "name": "res-allow", "uri": "/res/**", "control": "ALLOW", "accessLevel": "READ", "roles": ["user"] },
                { "name": "res-deny", "uri": "/res/**", "control": "DENY", "accessLevel": "READ", "roles": ["user"] }
              ],
              "users": [
                { "username": "admin", "password": "admin", "roles": ["admin"], "groups": ["admins"] },
                { "username": "reader", "password": "read", "roles": ["user"], "groups": [] }
              ]
            }
            """;

    private static AclDomain load(String json) throws Exception {
        return JsonAclLoader.load(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void fullDocumentParses() throws Exception {
        var domain = load(FULL_CONFIG);

        assertThat(domain.name()).isEqualTo("JsonTest");

        // Roles with permission sets
        assertThat(domain.roles()).hasSize(2);
        assertThat(domain.role("admin").get().permissions()).isEqualTo(Set.of("*", "read"));
        assertThat(domain.role("user").get().permissions()).isEqualTo(Set.of("read"));

        // Group wired to its role and its member user
        var admins = domain.group("admins").get();
        assertThat(admins.explicitRoles()).extracting(Role::name).containsExactly("admin");
        assertThat(admins.members()).extracting(u -> u.username()).containsExactly("admin");

        // ACL rules: fields + control/level enums + role wiring
        assertThat(domain.aclRules()).hasSize(4);
        var adminAll = domain.aclRule("admin-all").get();
        assertThat(adminAll.uri()).isEqualTo("**");
        assertThat(adminAll.description()).isEqualTo("full control");
        assertThat(adminAll.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(adminAll.accessLevel()).isEqualTo(AclRule.AccessLevel.ALL);
        assertThat(adminAll.roles()).extracting(r -> r.name()).containsExactly("admin");
        assertThat(domain.aclRule("res-deny").get().control()).isEqualTo(AclRule.Control.DENY);

        // Users: password hashing, role and group wiring
        assertThat(domain.users()).hasSize(2);
        var admin = domain.user("admin").get();
        assertThat(admin.checkPassword("admin")).isTrue();
        assertThat(admin.checkPassword("wrong")).isFalse();
        assertThat(admin.groups()).extracting(g -> g.name()).containsExactly("admins");
        var reader = domain.user("reader").get();
        assertThat(reader.explicitRoles()).extracting(r -> r.name()).containsExactly("user");
        assertThat(reader.groups()).isEmpty();

        // Effective roles: explicit + group-inherited
        assertThat(domain.effectiveRoles(admin)).extracting(r -> r.name()).containsExactly("admin");
        assertThat(domain.effectiveRoles(reader)).extracting(r -> r.name()).containsExactly("user");

        // End-to-end decisions: ALLOW/ALL, DENY precedence, uncovered level, no match
        assertThat(domain.isAllowed(admin, "/anything", AclRule.AccessLevel.WRITE)).isTrue();
        assertThat(domain.isAllowed(reader, "/open/x", AclRule.AccessLevel.READ)).isTrue();
        assertThat(domain.isAllowed(reader, "/res/x", AclRule.AccessLevel.READ)).isFalse();
        assertThat(domain.isAllowed(reader, "/res/x", AclRule.AccessLevel.WRITE)).isFalse();
        assertThat(domain.isAllowed(reader, "/other", AclRule.AccessLevel.READ)).isFalse();
    }

    @Test void stringWithCommaSurvivesTokenization() throws Exception {
        var domain = load("""
                {
                  "domain": { "name": "Comma" },
                  "acls": [ { "name": "r1", "uri": "/a", "description": "read, write, all" } ]
                }
                """);
        assertThat(domain.aclRule("r1").get().description()).isEqualTo("read, write, all");
    }

    @Test void defaultsAppliedForMissingOptionalFields() throws Exception {
        var domain = load("""
                {
                  "domain": { "name": "Defaults" },
                  "roles": [ { "name": "plain" } ],
                  "acls": [ { "name": "bare", "uri": "/x" } ]
                }
                """);
        // role without a permissions array -> empty permission set
        assertThat(domain.role("plain").get().permissions()).isEmpty();
        // acl without control/accessLevel/roles -> ALLOW / READ / none
        var bare = domain.aclRule("bare").get();
        assertThat(bare.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(bare.accessLevel()).isEqualTo(AclRule.AccessLevel.READ);
        assertThat(bare.roles()).isEmpty();
        // groups/users sections omitted entirely
        assertThat(domain.groups()).isEmpty();
        assertThat(domain.users()).isEmpty();
    }

    @Test void missingDomainSectionThrows() {
        assertThatThrownBy(() -> load("{\"roles\": []}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain");
    }

    @Test void withCertsGeneratesDomainAndUserCerts() throws Exception {
        var domain = load("""
                {
                  "domain": { "name": "CertJson", "withCerts": true },
                  "users": [ { "username": "alice", "password": "a" } ]
                }
                """);
        // CA + one signed cert per user
        assertThat(domain.certificates()).hasSize(2);
        assertThat(domain.user("alice").get().certificates()).hasSize(1);
    }

    @Test void loadFromFileAndPath(@TempDir Path dir) throws Exception {
        var file = dir.resolve("acl.json");
        Files.writeString(file, FULL_CONFIG);

        assertThat(JsonAclLoader.load(file.toFile()).name()).isEqualTo("JsonTest");
        var viaPath = JsonAclLoader.load(file);
        assertThat(viaPath.name()).isEqualTo("JsonTest");
        assertThat(viaPath.users()).hasSize(2);
    }
}
