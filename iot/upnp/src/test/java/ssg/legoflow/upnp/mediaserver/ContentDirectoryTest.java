package ssg.legoflow.upnp.mediaserver;

import ssg.legoflow.upnp.dlna.DlnaMediaFormat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link ContentDirectory}.
 *
 * @since 0.1.0
 */
class ContentDirectoryTest {

    private ContentDirectory contentDirectory;
    private DidlLiteParser parser;

    @BeforeEach
    void setUp() {
        contentDirectory = new ContentDirectory();
        parser = new DidlLiteParser();
        buildTestLibrary();
    }

    @Test
    void testBrowse() {
        // Given
        // Root container has children added in setUp

        // When
        BrowseResult result = contentDirectory.browse("0",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN,
                "*", 0, 0, "");

        // Then
        assertThat(result.numberReturned()).isGreaterThan(0);
        assertThat(result.totalMatches()).isGreaterThan(0);
        List<ContentItem> items = parser.parse(result.didlXml());
        assertThat(items).isNotEmpty();
    }

    @Test
    void testBrowseMetadata() {
        // Given
        String objectId = "100";

        // When
        BrowseResult result = contentDirectory.browse(objectId,
                ContentDirectory.BrowseFlag.BROWSE_METADATA,
                "*", 0, 0, "");

        // Then
        assertThat(result.numberReturned()).isEqualTo(1);
        assertThat(result.totalMatches()).isEqualTo(1);
        List<ContentItem> items = parser.parse(result.didlXml());
        assertThat(items).hasSize(1);
        assertThat(items.getFirst().getTitle()).isEqualTo("Track1");
    }

    @Test
    void testSearch() {
        // When
        BrowseResult result = contentDirectory.search("0",
                "dc:title contains \"Track1\"",
                "*", 0, 0, "");

        // Then
        assertThat(result.numberReturned()).isGreaterThanOrEqualTo(1);
        List<ContentItem> items = parser.parse(result.didlXml());
        assertThat(items).extracting(ContentItem::getTitle)
                .anyMatch(t -> t.contains("Track1"));
    }

    @Test
    void testSearchCapabilities() {
        // When
        String caps = contentDirectory.getSearchCapabilities();

        // Then
        assertThat(caps).contains("dc:title");
        assertThat(caps).contains("dc:creator");
    }

    @Test
    void testSystemUpdateId() {
        // Given
        long initialId = contentDirectory.getSystemUpdateId();

        // When
        var item = new ContentItem("999", "0", "New Item", ContentItemType.AUDIO_ITEM);
        contentDirectory.addContent(item);

        // Then
        assertThat(contentDirectory.getSystemUpdateId()).isGreaterThan(initialId);
    }

    @Test
    void testDidlLiteParsing() {
        // Given
        BrowseResult result = contentDirectory.browse("10",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN,
                "*", 0, 0, "");

        // When
        List<ContentItem> items = parser.parse(result.didlXml());

        // Then
        assertThat(items).isNotEmpty();
        for (ContentItem item : items) {
            assertThat(item.getId()).isNotEmpty();
            assertThat(item.getTitle()).isNotEmpty();
        }
    }

    @Test
    void testContentTree() {
        // Given/When - browse root
        BrowseResult rootResult = contentDirectory.browse("0",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN,
                "*", 0, 0, "");
        List<ContentItem> rootItems = parser.parse(rootResult.didlXml());

        // Then - root has Music container
        assertThat(rootItems).extracting(ContentItem::getTitle)
                .contains("Music");

        // Browse Music container
        BrowseResult musicResult = contentDirectory.browse("1",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN,
                "*", 0, 0, "");
        List<ContentItem> musicItems = parser.parse(musicResult.didlXml());
        assertThat(musicItems).isNotEmpty();
    }

    @Test
    void testAddRemoveContent() {
        // Given
        long initialUpdateId = contentDirectory.getSystemUpdateId();
        var item = new ContentItem("888", "0", "Temp Track", ContentItemType.AUDIO_ITEM);

        // When - add
        contentDirectory.addContent(item);
        assertThat(contentDirectory.getItem("888")).isNotNull();
        assertThat(contentDirectory.getSystemUpdateId()).isGreaterThan(initialUpdateId);

        // When - remove
        long afterAddUpdateId = contentDirectory.getSystemUpdateId();
        boolean removed = contentDirectory.removeContent("888");

        // Then
        assertThat(removed).isTrue();
        assertThat(contentDirectory.getItem("888")).isNull();
        assertThat(contentDirectory.getSystemUpdateId()).isGreaterThan(afterAddUpdateId);
    }

    @Test
    void testAddContentOfContainerTypeIsBrowsableAndLinksChildren() {
        // Pin: a container-typed ContentItem added through addContent (the
        // ContentItem API — not the ContentContainer addContainer path)
        // MUST be indexed in the container map. Browse resolves a
        // container through that map, so before the index pin a container
        // added this way was silently un-browsable (browse returned 0
        // children) and items whose parentId was the container never
        // linked to it — the reference control point's live run was the
        // first to surface it, but the gap was unit-testable here.
        var video = new ContentItem("2", "0", "Video", ContentItemType.CONTAINER);
        contentDirectory.addContent(video);

        var clip = new ContentItem("20", "2", "Clip", ContentItemType.VIDEO_ITEM);
        contentDirectory.addContent(clip);

        // The container is a child of the root...
        List<ContentItem> rootChildren = parser.parse(contentDirectory.browse("0",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN, "*", 0, 0, "").didlXml());
        assertThat(rootChildren).extracting(ContentItem::getId).contains("2");
        assertThat(rootChildren).extracting(ContentItem::getType)
                .anyMatch(type -> type == ContentItemType.CONTAINER);

        // ...and its children link to it — the exact shape the reference
        // CP pins (root browse -> container browse -> the two items).
        BrowseResult children = contentDirectory.browse("2",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN, "*", 0, 0, "");
        assertThat(children.numberReturned()).isEqualTo(1);
        assertThat(children.totalMatches()).isEqualTo(1);
        List<ContentItem> items = parser.parse(children.didlXml());
        assertThat(items).extracting(ContentItem::getId).containsExactly("20");
        assertThat(items).extracting(ContentItem::getTitle).containsExactly("Clip");
    }

    @Test
    void testRemoveContentUnindexesContainer() {
        // Pin (both add arms): removing a container un-indexes it, so it
        // is no longer browsable — a removed container left in the
        // container map would keep answering Browse with its stale tree.
        var pictures = new ContentItem("3", "0", "Pictures", ContentItemType.CONTAINER);
        contentDirectory.addContent(pictures);
        var photo = new ContentItem("30", "3", "Photo", ContentItemType.IMAGE_ITEM);
        contentDirectory.addContent(photo);
        var movies = new ContentContainer("4", "0", "Movies", true);
        contentDirectory.addContainer(movies);

        assertThat(contentDirectory.browse("3",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN, "*", 0, 0, "")
                .numberReturned()).isEqualTo(1);

        assertThat(contentDirectory.removeContent("3")).isTrue();
        assertThat(contentDirectory.getContainer("3")).isNull();
        assertThat(contentDirectory.browse("3",
                ContentDirectory.BrowseFlag.BROWSE_DIRECT_CHILDREN, "*", 0, 0, "")
                .numberReturned()).isEqualTo(0);

        assertThat(contentDirectory.removeContent("4")).isTrue();
        assertThat(contentDirectory.getContainer("4")).isNull();
    }

    private void buildTestLibrary() {
        var music = new ContentContainer("1", "0", "Music", true);
        contentDirectory.addContainer(music);

        var album = new ContentContainer("10", "1", "Album1", true);
        contentDirectory.addContainer(album);

        var track1 = new ContentItem("100", "10", "Track1", ContentItemType.AUDIO_ITEM);
        track1.setCreator("Artist1")
                .setDuration(Duration.ofMinutes(3))
                .setProtocolInfo(DlnaMediaFormat.MP3.toProtocolInfo());
        contentDirectory.addContent(track1);

        var track2 = new ContentItem("101", "10", "Track2", ContentItemType.AUDIO_ITEM);
        track2.setCreator("Artist1")
                .setDuration(Duration.ofMinutes(4));
        contentDirectory.addContent(track2);
    }
}
