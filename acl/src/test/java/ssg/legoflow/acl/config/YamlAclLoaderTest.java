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
 * Contract tests for {@link YamlAclLoader} against the subset the minimal parser
 * supports: block mappings, lists of block mappings with continuation keys, and
 * scalar items. Multi-value fields are single scalars (the parser does not split
 * comma lists or nested value-lists).
 */
class YamlAclLoaderTest {

    static final String FULL_YAML = """
            tags:
              - alpha
              - beta
            domain:
              name: YamlTest
              keySize: 2048
              validityYears: 10
              withCerts: false
              roles:
                - name: admin
                  permissions: "*"
                - name: user
                  permissions: read
              groups:
                - name: admins
                  roles: admin
                  members: admin
              acls:
                - name: admin-all
                  uri: "**"
                  control: ALLOW
                  accessLevel: ALL
                  roles: admin
                - name: res-allow
                  uri: "/res/**"
                  accessLevel: READ
                  roles: user
              users:
                - username: admin
                  password: admin
                  roles: admin
                  groups: admins
                - username: reader
                  password: read
                  roles: user
            """;

    private static AclDomain load(String yaml) throws Exception {
        return YamlAclLoader.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void fullDocumentParses() throws Exception {
        var domain = load(FULL_YAML);

        // Explicit numeric keySize/validityYears — a Long through an (int) cast
        // used to throw ClassCastException here
        assertThat(domain.name()).isEqualTo("YamlTest");

        assertThat(domain.roles()).hasSize(2);
        assertThat(domain.role("admin").orElseThrow().permissions()).isEqualTo(Set.of("*"));
        assertThat(domain.role("user").orElseThrow().permissions()).isEqualTo(Set.of("read"));

        var admins = domain.group("admins").orElseThrow();
        assertThat(admins.explicitRoles()).extracting(Role::name).containsExactly("admin");
        assertThat(admins.members()).extracting(u -> u.username()).containsExactly("admin");

        assertThat(domain.aclRules()).hasSize(2);
        var adminAll = domain.aclRule("admin-all").orElseThrow();
        assertThat(adminAll.uri()).isEqualTo("**");
        assertThat(adminAll.control()).isEqualTo(AclRule.Control.ALLOW);
        assertThat(adminAll.accessLevel()).isEqualTo(AclRule.AccessLevel.ALL);
        assertThat(adminAll.roles()).extracting(r -> r.name()).containsExactly("admin");
        // control omitted on res-allow -> default ALLOW
        assertThat(domain.aclRule("res-allow").orElseThrow().control()).isEqualTo(AclRule.Control.ALLOW);

        assertThat(domain.users()).hasSize(2);
        var admin = domain.user("admin").orElseThrow();
        assertThat(admin.checkPassword("admin")).isTrue();
        assertThat(admin.groups()).extracting(g -> g.name()).containsExactly("admins");
        var reader = domain.user("reader").orElseThrow();
        assertThat(reader.explicitRoles()).extracting(r -> r.name()).containsExactly("user");
        // groups omitted on reader -> none
        assertThat(reader.groups()).isEmpty();

        // End-to-end: group-inherited role grants the ALLOW/ALL rule
        assertThat(domain.isAllowed(admin, "/anything", AclRule.AccessLevel.WRITE)).isTrue();
        assertThat(domain.isAllowed(reader, "/res/x", AclRule.AccessLevel.READ)).isTrue();
        assertThat(domain.isAllowed(reader, "/other", AclRule.AccessLevel.READ)).isFalse();
    }

    @Test void omittedDomainFieldsUseBuilderDefaults() throws Exception {
        var domain = load("""
                domain:
                  name: YamlMin
                """);
        // no keySize/validityYears/withCerts, no section lists -> builder defaults
        assertThat(domain.name()).isEqualTo("YamlMin");
        assertThat(domain.roles()).isEmpty();
        assertThat(domain.groups()).isEmpty();
        assertThat(domain.aclRules()).isEmpty();
        assertThat(domain.users()).isEmpty();
    }

    @Test void missingDomainSectionThrows() {
        assertThatThrownBy(() -> load("""
                other:
                  name: X
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain");
    }

    @Test void strayTopLevelListItemIsTolerated() throws Exception {
        // A top-level "- key: value" line falls into the minimal parser's list-item
        // branch; it must not break the domain parse.
        var domain = load("""
                - stray: entry
                domain:
                  name: YamlStray
                """);
        assertThat(domain.name()).isEqualTo("YamlStray");
    }

    @Test void withCertsTrueGeneratesCerts() throws Exception {
        var domain = load("""
                domain:
                  name: CertYaml
                  withCerts: true
                  users:
                    - username: alice
                      password: a
                """);
        // CA + one signed cert per user
        assertThat(domain.certificates()).hasSize(2);
        assertThat(domain.user("alice").orElseThrow().certificates()).hasSize(1);
    }

    @Test void loadFileAndPath(@TempDir Path dir) throws Exception {
        var file = dir.resolve("acl.yaml");
        Files.writeString(file, FULL_YAML);

        assertThat(YamlAclLoader.load(file.toFile()).name()).isEqualTo("YamlTest");
        var viaPath = YamlAclLoader.load(file);
        assertThat(viaPath.name()).isEqualTo("YamlTest");
        assertThat(viaPath.users()).hasSize(2);
    }
}
