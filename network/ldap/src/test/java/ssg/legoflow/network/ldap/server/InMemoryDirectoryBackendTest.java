package ssg.legoflow.network.ldap.server;

import ssg.legoflow.network.ldap.protocol.*;
import ssg.legoflow.network.ldap.filter.SearchFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Full operation surface of {@link InMemoryDirectoryBackend}: bind
 * (anonymous/simple/success/failure), search (all three scopes, types-only,
 * size limit, every filter kind, attribute filtering), compare, add/delete
 * (incl. negative results), modify (add/merge, delete-all/delete-value/
 * delete-to-empty, replace, replace-to-empty), modifyDN (with/without
 * newSuperior, root parent), extended (unsupported).
 */
class InMemoryDirectoryBackendTest {

    private InMemoryDirectoryBackend backend;

    private static LdapAttribute attr(String type, String... values) {
        var list = new java.util.ArrayList<byte[]>();
        for (String v : values) list.add(v.getBytes(StandardCharsets.UTF_8));
        return new LdapAttribute(type, list);
    }

    private static SearchRequest search(String base, SearchScope scope,
                                        int sizeLimit, boolean typesOnly,
                                        SearchFilter filter, List<String> attrs) {
        return new SearchRequest(base, scope, DerefAliases.NEVER_DEREF_ALIASES,
                sizeLimit, 0, typesOnly, filter, attrs);
    }

    @BeforeEach
    void setUp() {
        backend = new InMemoryDirectoryBackend();
        backend.addEntry("ou=people,dc=lego,dc=flow",
                List.of(attr("objectClass", "organizationalUnit")));
        backend.addEntry("cn=alice,ou=people,dc=lego,dc=flow",
                List.of(attr("cn", "alice"), attr("sn", "smith"), attr("mail", "alice@example.com"),
                        attr("age", "30")));
        backend.addEntry("cn=bob,ou=people,dc=lego,dc=flow",
                List.of(attr("cn", "bob"), attr("sn", "bob"), attr("age", "45")));
        backend.addEntry("cn=admin,dc=lego,dc=flow",
                List.of(attr("cn", "admin")));
        backend.setCredentials("cn=alice,ou=people,dc=lego,dc=flow", "secret");
    }

    // ---- bind ----

    @Test
    void anonymousBindSucceeds() {
        var result = backend.bind(new BindRequest(3, "",
                new BindRequest.AuthenticationChoice.Anonymous()));
        assertThat(result.resultCode()).isEqualTo(LdapResultCode.SUCCESS);
    }

    @Test
    void emptySimpleBindIsAnonymousAndSucceeds() {
        var result = backend.bind(new BindRequest(3, "",
                new BindRequest.AuthenticationChoice.Simple("")));
        assertThat(result.resultCode()).isEqualTo(LdapResultCode.SUCCESS);
    }

    @Test
    void simpleBindWithCorrectCredentialsSucceeds() {
        var result = backend.bind(new BindRequest(3, "CN=alice, ou=people,dc=lego,dc=flow",
                new BindRequest.AuthenticationChoice.Simple("secret")));
        assertThat(result.resultCode()).isEqualTo(LdapResultCode.SUCCESS);
    }

    @Test
    void simpleBindWithWrongPasswordFails() {
        var result = backend.bind(new BindRequest(3, "cn=alice,ou=people,dc=lego,dc=flow",
                new BindRequest.AuthenticationChoice.Simple("nope")));
        assertThat(result.resultCode()).isEqualTo(LdapResultCode.INVALID_CREDENTIALS);
    }

    @Test
    void simpleBindForUnknownDnFails() {
        var result = backend.bind(new BindRequest(3, "cn=ghost,dc=lego,dc=flow",
                new BindRequest.AuthenticationChoice.Simple("secret")));
        assertThat(result.resultCode()).isEqualTo(LdapResultCode.INVALID_CREDENTIALS);
    }

    // ---- search ----

    @Test
    void searchBaseObjectScope() {
        var results = backend.search(search("cn=alice,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, false,
                new SearchFilter.Present("cn"), List.of()));
        assertThat(results).hasSize(1);
        assertThat(results.get(0).objectName()).isEqualTo("cn=alice,ou=people,dc=lego,dc=flow");
    }

    @Test
    void searchSingleLevelScope() {
        var results = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false,
                new SearchFilter.Present("cn"), List.of()));
        assertThat(results).extracting(SearchResultEntry::objectName)
                .containsExactlyInAnyOrder(
                        "cn=alice,ou=people,dc=lego,dc=flow",
                        "cn=bob,ou=people,dc=lego,dc=flow");
    }

    @Test
    void searchWholeSubtreeScope() {
        var results = backend.search(search("dc=lego,dc=flow",
                SearchScope.WHOLE_SUBTREE, 0, false,
                new SearchFilter.Present("cn"), List.of()));
        assertThat(results).extracting(SearchResultEntry::objectName)
                .containsExactlyInAnyOrder(
                        "cn=alice,ou=people,dc=lego,dc=flow",
                        "cn=bob,ou=people,dc=lego,dc=flow",
                        "cn=admin,dc=lego,dc=flow");
    }

    @Test
    void searchTypesOnlyReturnsEmptyValues() {
        var results = backend.search(search("cn=alice,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, true,
                new SearchFilter.Present("cn"), List.of()));
        assertThat(results).hasSize(1);
        for (LdapAttribute a : results.get(0).attributes()) {
            assertThat(a.values()).isEmpty();
        }
        assertThat(results.get(0).attributes()).extracting(LdapAttribute::type)
                .contains("cn", "sn", "mail", "age");
    }

    @Test
    void searchSizeLimitTruncatesResults() {
        var results = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 1, false,
                new SearchFilter.Present("cn"), List.of()));
        assertThat(results).hasSize(1);
    }

    @Test
    void searchAttributeFiltering() {
        var results = backend.search(search("cn=alice,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, false,
                new SearchFilter.Present("cn"), List.of("CN")));
        assertThat(results.get(0).attributes()).extracting(LdapAttribute::type)
                .containsExactly("cn");
    }

    @Test
    void searchEqualityFilterMatchAndMiss() {
        var hit = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false,
                new SearchFilter.EqualityMatch("sn", "smith".getBytes(StandardCharsets.UTF_8)),
                List.of()));
        assertThat(hit).hasSize(1);
        var miss = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false,
                new SearchFilter.EqualityMatch("sn", "nobody".getBytes(StandardCharsets.UTF_8)),
                List.of()));
        assertThat(miss).isEmpty();
    }

    @Test
    void searchSubstringFilter() {
        var hit = backend.search(search("dc=lego,dc=flow",
                SearchScope.WHOLE_SUBTREE, 0, false,
                new SearchFilter.Substrings("mail", "ali", List.of(), "example.com"),
                List.of()));
        assertThat(hit).extracting(SearchResultEntry::objectName)
                .containsExactly("cn=alice,ou=people,dc=lego,dc=flow");
    }

    @Test
    void searchComparisonFilters() {
        var ge = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false,
                new SearchFilter.GreaterOrEqual("age", "40".getBytes(StandardCharsets.UTF_8)),
                List.of()));
        assertThat(ge).extracting(SearchResultEntry::objectName)
                .containsExactly("cn=bob,ou=people,dc=lego,dc=flow");
        var le = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false,
                new SearchFilter.LessOrEqual("age", "30".getBytes(StandardCharsets.UTF_8)),
                List.of()));
        assertThat(le).extracting(SearchResultEntry::objectName)
                .containsExactly("cn=alice,ou=people,dc=lego,dc=flow");
    }

    @Test
    void searchApproxFilterMatchesValue() {
        var results = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false,
                new SearchFilter.ApproxMatch("cn", "ALICE".getBytes(StandardCharsets.UTF_8)),
                List.of()));
        assertThat(results).hasSize(1);
    }

    @Test
    void searchCompoundAndOrNotFilters() {
        var and = SearchFilter.and(
                new SearchFilter.EqualityMatch("sn", "smith".getBytes(StandardCharsets.UTF_8)),
                new SearchFilter.EqualityMatch("age", "30".getBytes(StandardCharsets.UTF_8)));
        assertThat(backend.search(search("ou=people,dc=lego,dc=flow", SearchScope.SINGLE_LEVEL,
                0, false, and, List.of()))).hasSize(1);

        var or = SearchFilter.or(
                new SearchFilter.EqualityMatch("cn", "bob".getBytes(StandardCharsets.UTF_8)),
                new SearchFilter.Present("no-such-attr"));
        assertThat(backend.search(search("ou=people,dc=lego,dc=flow", SearchScope.SINGLE_LEVEL,
                0, false, or, List.of()))).hasSize(1);

        var not = SearchFilter.not(new SearchFilter.Present("mail"));
        var notResults = backend.search(search("ou=people,dc=lego,dc=flow",
                SearchScope.SINGLE_LEVEL, 0, false, not, List.of()));
        assertThat(notResults).extracting(SearchResultEntry::objectName)
                .containsExactly("cn=bob,ou=people,dc=lego,dc=flow");
    }

    @Test
    void searchExtensibleFilterNeverMatches() {
        // documented: the in-memory backend does not implement extensible matching
        var results = backend.search(search("dc=lego,dc=flow", SearchScope.WHOLE_SUBTREE,
                0, false, new SearchFilter.ExtensibleMatch(null, "cn",
                "x".getBytes(StandardCharsets.UTF_8), false), List.of()));
        assertThat(results).isEmpty();
    }

    // ---- compare ----

    @Test
    void compareHitAndMiss() {
        assertThat(backend.compare(new CompareRequest("cn=alice,ou=people,dc=lego,dc=flow",
                "mail", "ALICE@example.com".getBytes(StandardCharsets.UTF_8)))).isTrue();
        assertThat(backend.compare(new CompareRequest("cn=alice,ou=people,dc=lego,dc=flow",
                "mail", "other@example.com".getBytes(StandardCharsets.UTF_8)))).isFalse();
        assertThat(backend.compare(new CompareRequest("cn=ghost,dc=lego,dc=flow",
                "cn", "x".getBytes(StandardCharsets.UTF_8)))).isFalse();
    }

    // ---- add / delete ----

    @Test
    void addAndDuplicate() {
        assertThat(backend.add(new AddRequest("cn=new,dc=lego,dc=flow",
                List.of(attr("cn", "new")))).resultCode()).isEqualTo(LdapResultCode.SUCCESS);
        assertThat(backend.add(new AddRequest("cn=new,dc=lego,dc=flow",
                List.of(attr("cn", "new")))).resultCode()).isEqualTo(LdapResultCode.ENTRY_ALREADY_EXISTS);
    }

    @Test
    void deleteAndNoSuchObject() {
        assertThat(backend.delete(new DeleteRequest("cn=admin,dc=lego,dc=flow")).resultCode())
                .isEqualTo(LdapResultCode.SUCCESS);
        assertThat(backend.delete(new DeleteRequest("cn=admin,dc=lego,dc=flow")).resultCode())
                .isEqualTo(LdapResultCode.NO_SUCH_OBJECT);
    }

    // ---- modify ----

    @Test
    void modifyAddNewAttributeAndMerge() {
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.ADD, attr("mail", "bob@example.com")))));
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.ADD, attr("mail", "bob@other.com")))));
        var results = backend.search(search("cn=bob,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, false, new SearchFilter.Present("mail"), List.of()));
        assertThat(results.get(0).attributes().stream()
                .filter(a -> a.type().equals("mail"))
                .findFirst().orElseThrow().values())
                .hasSize(2);
    }

    @Test
    void modifyDeleteAllValuesByType() {
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.DELETE, attr("age")))));
        var results = backend.search(search("cn=bob,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, false, new SearchFilter.Present("age"), List.of()));
        assertThat(results).isEmpty();
    }

    @Test
    void modifyDeleteSpecificValueKeepsRemainder() {
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.ADD,
                        attr("mail", "a@x", "b@x")))));
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.DELETE,
                        attr("mail", "a@x")))));
        var results = backend.search(search("cn=bob,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, false, new SearchFilter.Present("mail"), List.of()));
        assertThat(results.get(0).attributes().stream()
                .filter(a -> a.type().equals("mail"))
                .findFirst().orElseThrow().values())
                .hasSize(1);
    }

    @Test
    void modifyReplaceAndReplaceToEmpty() {
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.REPLACE, attr("sn", "robert")))));
        var replaced = backend.compare(new CompareRequest("cn=bob,ou=people,dc=lego,dc=flow",
                "sn", "robert".getBytes(StandardCharsets.UTF_8)));
        assertThat(replaced).isTrue();
        backend.modify(new ModifyRequest("cn=bob,ou=people,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.REPLACE, attr("sn")))));
        var results = backend.search(search("cn=bob,ou=people,dc=lego,dc=flow",
                SearchScope.BASE_OBJECT, 0, false, new SearchFilter.Present("sn"), List.of()));
        assertThat(results).isEmpty();
    }

    @Test
    void modifyNonexistentEntryFails() {
        assertThat(backend.modify(new ModifyRequest("cn=ghost,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.ADD, attr("cn", "x")))))
                .resultCode()).isEqualTo(LdapResultCode.NO_SUCH_OBJECT);
    }

    // ---- modifyDN ----

    @Test
    void modifyDnWithoutNewSuperiorKeepsParent() {
        assertThat(backend.modifyDn(new ModifyDnRequest(
                "cn=alice,ou=people,dc=lego,dc=flow", "cn=alicia", true, null)).resultCode())
                .isEqualTo(LdapResultCode.SUCCESS);
        assertThat(backend.size()).isEqualTo(4); // rename, not a new entry
        assertThat(backend.compare(new CompareRequest("cn=alicia,ou=people,dc=lego,dc=flow",
                "sn", "smith".getBytes(StandardCharsets.UTF_8)))).isTrue();
    }

    @Test
    void modifyDnWithNewSuperior() {
        assertThat(backend.modifyDn(new ModifyDnRequest(
                "cn=admin,dc=lego,dc=flow", "cn=radmin", true, "ou=people,dc=lego,dc=flow")).resultCode())
                .isEqualTo(LdapResultCode.SUCCESS);
        assertThat(backend.compare(new CompareRequest("cn=radmin,ou=people,dc=lego,dc=flow",
                "cn", "admin".getBytes(StandardCharsets.UTF_8)))).isTrue();
    }

    @Test
    void modifyDnToRootParent() {
        assertThat(backend.modifyDn(new ModifyDnRequest(
                "cn=admin,dc=lego,dc=flow", "ou=admins", true, null)).resultCode())
                .isEqualTo(LdapResultCode.SUCCESS);
        assertThat(backend.compare(new CompareRequest("ou=admins,dc=lego,dc=flow",
                "cn", "admin".getBytes(StandardCharsets.UTF_8)))).isTrue();
    }

    @Test
    void modifyDnNonexistentEntryFails() {
        assertThat(backend.modifyDn(new ModifyDnRequest(
                "cn=ghost,dc=lego,dc=flow", "cn=x", true, null)).resultCode())
                .isEqualTo(LdapResultCode.NO_SUCH_OBJECT);
    }

    // ---- extended ----

    @Test
    void extendedOperationsUnsupported() {
        var response = backend.extended(new ExtendedRequest("1.3.6.1.4.1.1466.20687", null));
        assertThat(response.result().resultCode())
                .isEqualTo(LdapResultCode.UNWILLING_TO_PERFORM);
    }
}
