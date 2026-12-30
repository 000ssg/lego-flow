package ssg.legoflow.upnp.mediaserver;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
/**
 * Compliance tests for ContentDirectory:1 features: SystemUpdateID,
 * ContainerUpdateIDs, Search action, and search capabilities.
 *
 * @since 0.1.0
 */
class ContentDirectoryComplianceTest {

    private ContentDirectory cd;

    @BeforeEach
    void setUp() {
        cd = new ContentDirectory();
    }

    // --- SystemUpdateID ---

    @Test
    void testSystemUpdateIdInitiallyZero() {
        assertThat(cd.getSystemUpdateId()).isEqualTo(0);
    }

    @Test
    void testSystemUpdateIdIncrementsOnAddContent() {
        cd.addContent(new ContentItem("1", "0", "Track 1", ContentItemType.AUDIO_ITEM));
        assertThat(cd.getSystemUpdateId()).isEqualTo(1);

        cd.addContent(new ContentItem("2", "0", "Track 2", ContentItemType.AUDIO_ITEM));
        assertThat(cd.getSystemUpdateId()).isEqualTo(2);
    }

    @Test
    void testSystemUpdateIdIncrementsOnRemoveContent() {
        cd.addContent(new ContentItem("1", "0", "Track 1", ContentItemType.AUDIO_ITEM));
        long afterAdd = cd.getSystemUpdateId();

        cd.removeContent("1");
        assertThat(cd.getSystemUpdateId()).isGreaterThan(afterAdd);
    }

    @Test
    void testSystemUpdateIdIncrementsOnAddContainer() {
        cd.addContainer(new ContentContainer("music", "0", "Music", false));
        assertThat(cd.getSystemUpdateId()).isGreaterThan(0);
    }

    @Test
    void testSystemUpdateIdDoesNotChangeOnRemoveNonExistent() {
        cd.addContent(new ContentItem("1", "0", "Track 1", ContentItemType.AUDIO_ITEM));
        long before = cd.getSystemUpdateId();
        cd.removeContent("nonexistent");
        assertThat(cd.getSystemUpdateId()).isEqualTo(before);
    }

    // --- ContainerUpdateIDs ---

    @Test
    void testContainerUpdateIdsInitiallyEmpty() {
        assertThat(cd.getContainerUpdateIds()).isEmpty();
    }

    @Test
    void testContainerUpdateIdsTracksChanges() {
        cd.addContent(new ContentItem("1", "0", "Track 1", ContentItemType.AUDIO_ITEM));
        assertThat(cd.getContainerUpdateCount("0")).isEqualTo(1);
    }

    @Test
    void testContainerUpdateIdsMultipleAdds() {
        cd.addContent(new ContentItem("1", "0", "Track 1", ContentItemType.AUDIO_ITEM));
        cd.addContent(new ContentItem("2", "0", "Track 2", ContentItemType.AUDIO_ITEM));
        cd.addContent(new ContentItem("3", "0", "Track 3", ContentItemType.AUDIO_ITEM));
        assertThat(cd.getContainerUpdateCount("0")).isEqualTo(3);
    }

    @Test
    void testContainerUpdateIdsFormatString() {
        cd.addContent(new ContentItem("1", "0", "Track", ContentItemType.AUDIO_ITEM));
        String ids = cd.getContainerUpdateIds();
        assertThat(ids).contains("0");
        assertThat(ids).contains(",");
    }

    @Test
    void testContainerUpdateCountForUnknownContainer() {
        assertThat(cd.getContainerUpdateCount("nonexistent")).isEqualTo(0);
    }

    // --- Search ---

    @Test
    void testSearchByTitleContains() {
        cd.addContent(new ContentItem("1", "0", "Love Song", ContentItemType.AUDIO_ITEM));
        cd.addContent(new ContentItem("2", "0", "Rock Anthem", ContentItemType.AUDIO_ITEM));

        var result = cd.search("0", "dc:title contains \"Love\"", "*", 0, 0, "");
        assertThat(result.numberReturned()).isEqualTo(1);
        assertThat(result.totalMatches()).isEqualTo(1);
        assertThat(result.didlXml()).contains("Love Song");
    }

    @Test
    void testSearchWildcardMatchesAll() {
        cd.addContent(new ContentItem("1", "0", "Track 1", ContentItemType.AUDIO_ITEM));
        cd.addContent(new ContentItem("2", "0", "Track 2", ContentItemType.AUDIO_ITEM));

        var result = cd.search("0", "*", "*", 0, 0, "");
        assertThat(result.totalMatches()).isEqualTo(2);
    }

    @Test
    void testSearchInSpecificContainer() {
        var music = new ContentContainer("music", "0", "Music", false);
        cd.addContainer(music);
        var item1 = new ContentItem("1", "music", "Song A", ContentItemType.AUDIO_ITEM);
        cd.addContent(item1);
        var item2 = new ContentItem("2", "0", "Song B", ContentItemType.AUDIO_ITEM);
        cd.addContent(item2);

        var result = cd.search("music", "*", "*", 0, 0, "");
        assertThat(result.totalMatches()).isEqualTo(1);
    }

    @Test
    void testSearchCapabilities() {
        assertThat(cd.getSearchCapabilities()).contains("dc:title");
        assertThat(cd.getSearchCapabilities()).contains("upnp:class");
    }

    @Test
    void testSortCapabilities() {
        assertThat(cd.getSortCapabilities()).contains("dc:title");
    }

    @Test
    void testSearchReturnsUpdateId() {
        cd.addContent(new ContentItem("1", "0", "Track", ContentItemType.AUDIO_ITEM));
        var result = cd.search("0", "*", "*", 0, 0, "");
        assertThat(result.updateId()).isGreaterThan(0);
    }

    @Test
    void testSearchPagination() {
        for (int i = 1; i <= 10; i++) {
            cd.addContent(new ContentItem(String.valueOf(i), "0", "Track " + i, ContentItemType.AUDIO_ITEM));
        }

        var result = cd.search("0", "*", "*", 0, 3, "");
        assertThat(result.numberReturned()).isEqualTo(3);
        assertThat(result.totalMatches()).isEqualTo(10);
    }

    // --- SCPD ---

    @Test
    void testScpdContainsSearchAction() {
        var scpd = cd.generateScpd();
        assertThat(scpd).contains("<name>Search</name>");
    }

    @Test
    void testScpdContainsSystemUpdateIdVariable() {
        var scpd = cd.generateScpd();
        assertThat(scpd).contains("<name>SystemUpdateID</name>");
    }

    @Test
    void testScpdContainsContainerUpdateIdsVariable() {
        var scpd = cd.generateScpd();
        assertThat(scpd).contains("<name>ContainerUpdateIDs</name>");
    }

    @Test
    void testScpdContainsGetSystemUpdateIdAction() {
        var scpd = cd.generateScpd();
        assertThat(scpd).contains("<name>GetSystemUpdateID</name>");
    }

    // --- SCPD generation/parsing (model is the single source of truth) ---

    @Test
    void testScpdRoundTripParseOfGeneratedXml() {
        // Generation/parsing contract: the served XML is the model's
        // serialization, and the CP-side parser must reconstruct EXACTLY
        // that model — a drift in either half of the path breaks this.
        var parsed = ssg.legoflow.upnp.device.ScpdDocument.parseXml(cd.generateScpd());
        assertThat(parsed).isEqualTo(ContentDirectory.SCPD);
    }

    @Test
    void testScpdBrowseArgumentsMatchSpec() {
        // Spec pin: "Arguments for Browse()" (UPnP-av-ContentDirectory
        // v4-2015 §5.5.8, pinned in doc/specs) — the exact argument
        // names, directions, and related state variables. The same table
        // appears in v2-2006 §2.3.12. (The live reference control point
        // sends exactly these names through its SCPD-validated path.)
        var browse = ContentDirectory.SCPD.findAction("Browse");
        assertThat(browse).isPresent();
        assertThat(browse.get().arguments())
                .extracting(
                        ssg.legoflow.upnp.device.ArgumentDescription::name,
                        ssg.legoflow.upnp.device.ArgumentDescription::direction,
                        ssg.legoflow.upnp.device.ArgumentDescription::relatedStateVariable)
                .containsExactly(
                        tuple("ObjectID", "in", "A_ARG_TYPE_ObjectID"),
                        tuple("BrowseFlag", "in", "A_ARG_TYPE_BrowseFlag"),
                        tuple("Filter", "in", "A_ARG_TYPE_Filter"),
                        tuple("StartingIndex", "in", "A_ARG_TYPE_Index"),
                        tuple("RequestedCount", "in", "A_ARG_TYPE_Count"),
                        tuple("SortCriteria", "in", "A_ARG_TYPE_SortCriteria"),
                        tuple("Result", "out", "A_ARG_TYPE_Result"),
                        tuple("NumberReturned", "out", "A_ARG_TYPE_Count"),
                        tuple("TotalMatches", "out", "A_ARG_TYPE_Count"),
                        tuple("UpdateID", "out", "A_ARG_TYPE_UpdateID"));
    }

    @Test
    void testScpdBrowseFlagAllowedValuesMatchSpec() {
        // Spec pin: A_ARG_TYPE_BrowseFlag allowed values are EXACTLY
        // BrowseMetadata, BrowseDirectChildren (v4-2015 state-variable
        // table + §5.3.17; v2-2006 §2.3.12 — the anacrolix/dms reference
        // SCPD carries the same two values).
        var flag = ContentDirectory.SCPD.findStateVariable("A_ARG_TYPE_BrowseFlag");
        assertThat(flag).isPresent();
        assertThat(flag.get().allowedValues())
                .containsExactly("BrowseMetadata", "BrowseDirectChildren");
    }

    @Test
    void testBrowseHandlerResponseKeysMatchScpdOutputArguments() {
        // The handler's response map keys MUST be the SCPD's OUT argument
        // names (the spec's names) — a CP reading the response by the
        // SCPD argument name must find every key.
        var device = new MediaServerDevice("Scpd Key Test");
        var result = device.handleAction(ContentDirectory.SERVICE_ID, "Browse",
                Map.of("ObjectID", "0", "BrowseFlag", "BrowseDirectChildren",
                        "Filter", "*", "StartingIndex", "0",
                        "RequestedCount", "0", "SortCriteria", ""));
        var expected = ContentDirectory.SCPD.findAction("Browse").orElseThrow()
                .outputArguments().stream()
                .map(ssg.legoflow.upnp.device.ArgumentDescription::name)
                .toList();
        assertThat(result.keySet()).containsExactlyInAnyOrderElementsOf(expected);
    }
}
