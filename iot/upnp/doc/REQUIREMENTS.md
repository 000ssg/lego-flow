# UPnP/DLNA Module — Requirements

## Timeline Overview

- **Module Added**: May 2026
- **Tests**: 566
- **Dependencies**: service (UDP), http (server), web-services (XML endpoints)
- **Standards**: UPnP Device Architecture 1.0/2.0, DLNA Guidelines

---

## Requirements

### SSDP Discovery
1. Send M-SEARCH multicast requests to 239.255.255.250:1900 with configurable search target (ST)
2. Listen for M-SEARCH responses (unicast) and NOTIFY advertisements (multicast)
3. Parse SSDP headers: USN, NT/ST, LOCATION, CACHE-CONTROL, SERVER
4. Maintain device cache with expiry based on CACHE-CONTROL max-age
5. Support ssdp:alive, ssdp:byebye, and ssdp:update notification sub-types
6. Use service module MulticastDataChannel for UDP multicast transport

### SOAP Control
1. Construct SOAP 1.1 envelopes with correct XML namespaces for UPnP actions
2. Invoke actions via HTTP POST to service control URLs
3. Parse SOAP responses and extract output arguments
4. Handle SOAP faults with UPnP error codes (401 Invalid Action, 501 Action Failed, etc.)
5. Support action argument validation against SCPD definitions

### GENA Eventing
1. Send SUBSCRIBE requests with CALLBACK and NT headers to service event URLs
2. Parse subscription responses for SID (Subscription ID) and TIMEOUT
3. Receive NOTIFY callbacks with changed state variable values (XML body)
4. Support subscription renewal before timeout expiry
5. Send UNSUBSCRIBE requests on cleanup
6. Host HTTP callback endpoint for receiving event notifications

### ContentDirectory Service
1. Implement Browse action: ObjectID, BrowseFlag (BrowseMetadata, BrowseDirectChildren), Filter, StartingIndex, RequestedCount, SortCriteria
2. Implement Search action: ContainerID, SearchCriteria, Filter, StartingIndex, RequestedCount, SortCriteria
3. Implement GetSystemUpdateID for change detection
4. Parse and generate DIDL-Lite XML for items and containers
5. Support Dublin Core metadata (dc:title, dc:creator, dc:date) and UPnP metadata (upnp:class, upnp:genre, upnp:album)
6. Support resource elements with protocolInfo, size, duration, resolution attributes

### AVTransport Service
1. Implement SetAVTransportURI to load content for playback
2. Implement Play, Pause, Stop, Seek (REL_TIME, ABS_TIME) actions
3. Implement GetTransportInfo returning current transport state, status, and speed
4. Implement GetPositionInfo returning track duration, current position, URI
5. Implement GetMediaInfo returning media duration, URI, metadata
6. Maintain transport state machine: NO_MEDIA_PRESENT -> STOPPED -> PLAYING -> PAUSED_PLAYBACK with TRANSITIONING states
7. Validate state transitions and reject invalid ones

### RenderingControl Service
1. Implement GetVolume and SetVolume per channel (Master, LF, RF) with range 0-100
2. Implement GetMute and SetMute per channel
3. Support LastChange event variable for state change notification
4. Validate channel names and volume ranges

### Control Point
1. Discover devices via SSDP M-SEARCH
2. Fetch and parse device description XML (HTTP GET to LOCATION)
3. Fetch and parse service description XML (SCPD) for each service
4. Invoke service actions via SOAP
5. Subscribe to service events via GENA
6. Maintain device registry with automatic removal on byebye/expiry
7. Provide typed service proxies (ContentDirectory, AVTransport, RenderingControl)

### Demo Applications
1. DeviceDiscoveryDemo: discover and list all UPnP devices with device info
2. MediaBrowserDemo: connect to media server, browse content hierarchy
3. MediaPlaybackDemo: discover renderer and server, select content, play
4. EventSubscriptionDemo: subscribe to events, log state changes in real time
5. MediaServerDemo: expose local directory as UPnP/DLNA media server

---

## Commit: Wire ControlPoint to SsdpService for real network scanning (2026-06-25)

### Original Request
> "note: demo MCC applications should scan network for media devices and present lists of actually found ones. add button to refresh. do not limit all devices list to media related only, any found device (e.g. router) must be listed."

### Reformulated Requirements
1. ControlPoint must integrate with SsdpService for real SSDP multicast discovery (M-SEARCH ssdp:all)
2. On discovery, fetch device description XML from LOCATION URL via HTTP GET
3. Parse device description to extract deviceType, friendlyName, UDN, manufacturer, modelName
4. Classify devices: MediaServer → MediaServerProxy, MediaRenderer → MediaRendererProxy, everything else → generic DeviceProxy
5. ALL device types (routers, WAPs, printers, IoT gateways) must appear in the "All Devices" list
6. Add a "Refresh" button that triggers a fresh M-SEARCH scan on the network
7. Both Swing MCC and Web MCC must support real network scanning and refresh
8. Backward compatibility: in-process registerLocalServer/registerLocalRenderer still work

### Final Design Decisions
- ControlPoint accepts optional NetworkInterface in constructor; no-arg constructor falls back to local-only mode
- SsdpService created internally on start(), closed on stop()
- Device description fetches run on virtual threads via java.net.http.HttpClient (5s timeout)
- UDN extracted from USN (format uuid:xxx::urn:...) via extractUdn() utility
- DeviceProxy base class used for non-media devices (routers etc.) — same equals/hashCode based on UDN
- Swing DeviceListPanel gets a toolbar with "Refresh" button that disables during scan (3s wait for responses)
- React web app gets "All" tab in DevicePanel with device-type icons (globe for routers, printer for printers, etc.)
- Both app launchers (MediaControlCenterApp, MccWebApp) auto-detect suitable NetworkInterface (first up, non-loopback, multicast-capable, IPv4)
- MccJsonSerializer.deviceToJson includes baseUrl field instead of hardcoded manufacturer/modelName

### Implementation Details
- **ControlPoint.java** — full rewrite: SsdpService integration, SSDP event handling (DeviceDiscovered, DeviceLost, SearchResponse), HTTP description fetch on virtual threads, device classification via switch expression, AutoCloseable
- **DeviceListPanel.java** — added toolbar with Refresh button (SwingWorker-based, disables during scan)
- **MediaControlCenterApp.java** — added findSuitableInterface() to auto-detect network interface for SSDP
- **MccWebApp.java** — same findSuitableInterface() for web variant
- **MccReactApp.java** — added "All" tab to DevicePanel with device-type icons, refreshing state, allDevices prop
- **MccJsonSerializer.java** — replaced hardcoded manufacturer/modelName with baseUrl field

### Test Coverage
- All 197 existing upnp tests pass (no regressions)
- All 1886 project-wide tests pass
- ControlPoint tests verify backward compatibility with local-only mode

---

## Commit: Add drag-and-drop support for media playback in MCC demos (2026-06-25)

### Original Request
> "add drag'n'drop support for playing files from media server on media renderer or in-window player. keep selection of media server in one place (like now, for media renderer - in the other (to the right of selected media server) so it could be simple to drag'n'drop selection from media server to media renderer. use drag'n'drop to synchronize selected media renderer and in-window one."

### Reformulated Requirements
1. Content items in the browser must be draggable to the renderer panel (NowPlayingPanel) or local player
2. Layout must place media server + content browser on the LEFT and renderer + local player on the RIGHT for intuitive drag direction
3. Dropping on the renderer panel triggers SetAVTransportURI + Play on the selected media renderer
4. Dropping on the local player panel triggers local audio playback
5. Dragging between renderer and local player synchronizes playback (plays the same item)
6. Visual feedback: drop zone highlighting with colored borders during drag-over
7. Both Swing MCC and Web MCC (React) must support drag-and-drop
8. Playback control panel must also accept drops for quick play

### Final Design Decisions
- **Swing DnD**: custom `ContentItemTransferable` with dedicated `DataFlavor` for type-safe transfers; `TransferHandler` subclasses on each drop-target panel
- **React DnD**: HTML5 drag-and-drop API with JSON serialization via `dataTransfer.setData()`; CSS visual feedback with `.drag-over` class
- **Layout change**: Swing uses left/right JSplitPane (server+browser LEFT, renderer+local RIGHT); React uses CSS flexbox with `.left-column` / `.right-column`
- **Drop zone highlighting**: Swing uses colored borders (blue for renderer, green for local player); React uses CSS `.drop-zone` with `.drag-over` state
- **Cross-sync**: dragging from NowPlayingPanel to local player (or vice versa) plays the current item on the target
- **LocalPlaybackEngine** and **NowPlayingPanel** track `currentItem` for drag-source support

### Implementation Details
- **ContentItemTransferable.java** — NEW: custom Transferable with `CONTENT_ITEM_FLAVOR` DataFlavor for Swing DnD
- **ContentBrowserPanel.java** — updated ContentTransferHandler to use ContentItemTransferable instead of StringSelection
- **NowPlayingPanel.java** — added NowPlayingTransferHandler (drag source + drop target), currentItem tracking, dropAction consumer, blue border highlight
- **LocalPlaybackEngine.java** — added LocalPlayerTransferHandler on videoPanel (drag source + drop target), currentItem tracking, green border highlight
- **PlaybackControlPanel.java** — added PlaybackControlTransferHandler for drop-to-play, nowPlayingPanel field wiring
- **MediaControlCenter.java** — rearranged layout to LEFT (devices+browser) / RIGHT (renderer+local player); wired all DnD actions (renderer play, local play, cross-sync)
- **MccReactApp.java** — added LocalPlayerPanel React component, draggable content rows, drop zone handlers on NowPlayingPanel/LocalPlayerPanel, CSS for drag feedback and right-column layout

### Test Coverage
- All 197 existing upnp tests pass (no regressions)
- DnD functionality is UI-interactive; verified via compilation and manual testing patterns

---

## Commit: Add per-type device properties and fix tree root navigation (2026-06-25)

### Original Request
> "Add per-type properties view and show folders/files for media servers, and per-type properties for other devices. ensure tree navigation for media servers content. now there's no effect on clicking root."

### Reformulated Requirements
1. Show per-type properties when selecting a device: server shows content browser + protocol info, renderer shows transport/volume state, generic device shows info + services list
2. Media servers: existing content browser shows folders/files (already works); ensure tree navigation works from root
3. Generic devices (routers, printers, etc.): show device info (UDN, type, manufacturer, model, serial, base URL) and hosted services
4. Media renderers: show transport state, track URI, position/duration, volume/mute
5. Fix root tree click: clicking the root node in the content tree must always navigate back to root content, even when root is already selected
6. Both Swing and Web (React) MCC variants must support these features
7. Web variant needs enhanced device detail API endpoint returning extended properties

### Final Design Decisions
- **Swing**: new `DeviceDetailsPanel` with `CardLayout` — cards for server/renderer/device/empty; left-bottom area uses `CardLayout` switching between `ContentBrowserPanel` and `DeviceDetailsPanel` based on selected device type
- **React**: new `DeviceDetailsPanel` component fetching detailed device info from `/api/devices/{udn}` endpoint; shown instead of BrowserPanel when a non-server device is selected in the All tab
- **Root click fix**: added `MouseAdapter` on JTree that detects clicks on root node (path count == 1) and always calls `navigateTo()`, bypassing JTree's selection-change event limitation
- **Enhanced API**: `MccJsonSerializer.deviceDetailsToJson()` returns extended JSON with description XML fields, services array, renderer transport state, server protocol info

### Implementation Details
- **DeviceDetailsPanel.java** — NEW: Swing panel with CardLayout; server card (info + protocol table), renderer card (info + transport + refresh button), device card (info + services table), empty card
- **ContentBrowserPanel.java** — added MouseAdapter on tree for root node click handling (always navigates to root regardless of selection state)
- **MediaControlCenter.java** — added `leftBottomCards` JPanel with CardLayout switching between ContentBrowserPanel and DeviceDetailsPanel; wired device selection from All Devices tab to show appropriate card
- **MccJsonSerializer.java** — added `deviceDetailsToJson()` with extended fields: manufacturer, modelName, modelNumber, serialNumber, services array, renderer transport/volume, server protocolInfo
- **MccDeviceHandler.java** — `getDevice()` now uses `deviceDetailsToJson()` for rich device detail responses
- **MccReactApp.java** — added DeviceDetailsPanel component (fetches /api/devices/{udn}, shows per-type sections: General, Transport, Protocol Info, Services); updated DevicePanel with `onSelectDevice` prop; updated App with `selectedDevice` state; added CSS for details grid/table layout

### Test Coverage
- All 197 existing upnp tests pass (no regressions)
- Device details functionality is UI-interactive; verified via compilation

---

## Commit: Fix remote SOAP invocation, diagnostic messages, window close, and web server TCP listener (2026-06-25)

### Original Request
> "no actual lists from real media servers. add diagnostic messages if error retrieving info. check if mcc closes on closing the window. look like not. for web variant: url hangs. may be it should include some path also? check how exactly to open the web mcc window and use that line in the log, if host+port is not enough."

### Reformulated Requirements
1. Remote (network-discovered) media servers must actually return content lists via SOAP action invocation
2. Errors during content browsing, searching, and device info retrieval must be displayed to the user with diagnostic messages
3. MCC Swing window must properly exit the JVM when closed (not leave it running due to system tray)
4. Web MCC must actually listen on a TCP port and serve HTTP requests (not just set a `running` flag)
5. Web MCC URL (host:port) must be sufficient to open the React SPA in a browser

### Final Design Decisions
- **SOAP invocation in DeviceProxy**: Overrode `invokeAction()` in base `DeviceProxy` to parse the device description XML for service control URLs and use the existing `SoapClient` class for HTTP POST SOAP requests. Service descriptions are lazily parsed and cached. Control URLs are resolved against the device's base URL.
- **Diagnostic messages**: `ContentBrowserPanel.loadContent()` and `performSearch()` now display `JOptionPane` warning dialogs with unwrapped error messages. `ContentTreeModel.loadChildren()` logs warnings via SLF4J. The web handlers already had error JSON responses.
- **Window close**: `MediaControlCenter.shutdown()` now removes all tray icons and calls `System.exit(0)` to ensure the JVM terminates. The AWT system tray was keeping the JVM alive after `dispose()`.
- **Web server TCP listener**: `MccWebServer.start()` now opens a `ServerSocket`, binds to the configured port, and accepts connections on virtual threads. Each connection is handled by reading the HTTP request via `HttpProtocolCodec.parseRequest()`, dispatching through the `HttpServer` router, and writing the serialized response. Port 0 is supported for auto-assignment (used in tests).
- **URL path**: The root URL (`http://host:port/`) serves the React SPA index page — no additional path needed.

### Implementation Details
- **DeviceProxy.java** — major enhancement: added `SoapClient` integration, lazy service description parsing from `descriptionXml`, `findService()` with ID/type/partial matching, `resolveControlUrl()` for relative-to-absolute URL resolution, `getOrCreateSoapClient()` with lazy initialization, detailed error messages including available service IDs
- **ContentBrowserPanel.java** — added `showDiagnosticMessage()` for error display, `extractErrorMessage()` for unwrapping ExecutionException/RuntimeException chains, diagnostic JOptionPane in `loadContent()` and `performSearch()` error handlers
- **ContentTreeModel.java** — added SLF4J logger, `loadChildren()` now logs warnings with server name and error details
- **MediaControlCenter.java** — `shutdown()` now removes all `SystemTray` icons and calls `System.exit(0)` after `dispose()`
- **MccWebServer.java** — complete rewrite of `start()`/`stop()`: `ServerSocket` binding, virtual thread accept loop, `handleConnection()` reads HTTP request bytes, parses via `HttpProtocolCodec`, dispatches through `HttpServer.handleRequest()`, serializes and writes response. Added `readHttpRequest()` for proper HTTP header/body parsing with Content-Length support. `getPort()` returns actual bound port for port-0 auto-assignment.
- **MccWebServerTest.java** — changed to port 0 for auto-assignment, updated port assertion
- **MccApiRouterTest.java** — changed to port 0 for auto-assignment
- **MccPlaybackHandlerTest.java** — changed to port 0 for auto-assignment

### Test Coverage
- All 197 existing upnp tests pass (no regressions)
- All project-wide tests pass
- Web server tests verify actual TCP socket binding with auto-assigned ports

---

## Commit: Auto-select first server in MCC apps (2026-06-25)

### Original Request
> "neither mcc app lists actual folders/files."

### Reformulated Requirements
1. Both MCC apps (Swing and Web) must automatically display content from the first available media server on startup
2. Device selection must be preserved across list refreshes (e.g., when SSDP refresh repopulates lists)
3. If the previously selected device disappears, the first available device should be auto-selected
4. The content browser must populate immediately without requiring manual device clicks

### Final Design Decisions
- **Root cause**: Both MCC apps populated device lists correctly but never auto-selected a server, leaving the content browser empty. The data pipeline was proven correct by unit tests — the issue was purely in the UI wiring.
- **Swing MCC**: `DeviceListPanel.refreshDeviceLists()` now remembers previous selections, restores them after list repopulation (by matching UDN), and auto-selects the first entry if no previous selection exists. A new `restoreOrAutoSelect()` helper encapsulates the logic.
- **Web MCC React app**: `loadDevices()` callback now uses `setSelectedServer`/`setSelectedRenderer` with updater functions that preserve existing selections (if the device is still present) or auto-select the first device from the freshly loaded list.

### Implementation Details
- **DeviceListPanel.java** — `refreshDeviceLists()` now remembers selections before clearing models, then calls `restoreOrAutoSelect()` which tries to find the previous selection by UDN or falls back to index 0. This fires the selection listener, which triggers `ContentBrowserPanel.setServer()` → `loadContent("0")`.
- **MccReactApp.java** (APP_JS) — `loadDevices()` callback chains now auto-select the first server/renderer via React state updater functions that check for existing selections.

### Test Coverage
- All 197 existing upnp tests pass (no regressions)
- Auto-selection is verified by the selection listener chain: `refreshDeviceLists()` → auto-select → listener fires → `setServer()` → `browse("0")` → content displayed

---

## Commit: Rewrite XML parsers for real-world UPnP server compatibility (2026-06-25)

### Original Request
> "Still the problem. There's some process behind but no items listed for real servers. The servers do have data readable by other devices. Re-check specs/variants/versions. add widest support available."

### Reformulated Requirements
1. SOAP response parsing must correctly extract XML-escaped DIDL-Lite content from the `Result` output argument
2. SOAP response parsing must handle CDATA-wrapped content in output arguments
3. SOAP parsing must support any namespace prefix on envelope and action elements (not just `u:` and `s:`)
4. DIDL-Lite parsing must handle all real-world namespace prefix variations (dc:, DC:, default namespace, etc.)
5. DIDL-Lite parsing must support all UPnP AV ContentDirectory class hierarchies (storageFolder, musicAlbum, movieGenre, audioBroadcast, etc.)
6. DIDL-Lite parsing must handle multiple `<res>` elements per item (different formats/bitrates from transcoding servers)
7. ContentItemType must never throw exceptions for unrecognized UPnP classes — graceful fallback required
8. Device description parsing must tolerate missing optional fields (manufacturer, modelName default to "Unknown")
9. All parsers must handle special characters (XML entities), CDATA sections, and whitespace variations
10. Maximum compatibility with: MiniDLNA, Plex, Jellyfin, Windows Media Player, Kodi, Twonky, Asset UPnP, Universal Media Server, Serviio, TVMOBiLi, ReadyMedia

### Root Cause Analysis
The regex-based parsers had three critical bugs preventing real server content from displaying:
1. **SoapMessage.parseElements()** used `<(\\w+)>([^<]*)</\\1>` — the `[^<]*` pattern captured XML-escaped text literally, never unescaping entity references like `&lt;` → `<`. The `Result` argument containing DIDL-Lite XML was passed to DidlLiteParser still escaped, causing zero matches.
2. **SoapMessage.RESPONSE_PATTERN** hardcoded `u:` as the namespace prefix — real servers may use `m:`, `ns0:`, or no prefix at all.
3. **DidlLiteParser** used regex patterns like `<dc:title>([^<]*)</dc:title>` which hardcode namespace prefixes and can't handle CDATA sections or namespace variations.

### Final Design Decisions
- **Replace all regex-based XML parsing with javax.xml.parsers.DocumentBuilder** (DOM) for namespace-aware, standards-compliant parsing
- **SoapMessage**: DOM parser's `getTextContent()` automatically handles XML entity unescaping and CDATA sections, fixing the `Result` argument issue. `getElementsByTagNameNS()` handles any namespace prefix.
- **DidlLiteParser**: namespace-aware DOM parsing with `getElementsByTagNameNS()` for DIDL-Lite, Dublin Core, and UPnP elements. Fallback to local name matching for servers with missing namespace declarations.
- **ContentItemType**: added TEXT_ITEM and GENERIC_ITEM enum values. `fromUpnpClass()` rewritten with hierarchical prefix matching — never throws, always returns best-effort match.
- **DeviceDescription**: DOM-based parsing with `getChildText()` helper. manufacturer and modelName default to "Unknown" instead of throwing.
- **Security**: all DOM parsers configured to block external DTDs and entities (XXE prevention)
- Serialization methods left as StringBuilder-based (they generate our own well-formed XML, no compatibility issue)

### Implementation Details
- **SoapMessage.java** — complete rewrite of parseRequest(), parseResponse(), parseFault() using namespace-aware DOM parser. New helpers: parseXmlDocument(), findSoapBody(), findFaultElement(), parseFaultFromDom(), extractChildElements(), findFirstChildElement(). Removed all regex patterns. Key fix: getTextContent() auto-unescapes XML entities in Result argument.
- **DidlLiteParser.java** — complete rewrite of parse(), parseContainerElement(), parseItemElement() using namespace-aware DOM parser. New helpers: parseXmlDocument(), getElementText(), setOptionalText(), parseResElement(). Added SLF4J logging for parse errors. Malformed XML returns empty list (never throws). Multiple `<res>` elements supported.
- **ContentItemType.java** — added TEXT_ITEM ("object.item.textItem") and GENERIC_ITEM ("object.item") enum values. Rewrote fromUpnpClass() with comprehensive prefix matching for all UPnP AV ContentDirectory:1/2/3/4 classes plus vendor-specific keyword-based fallback. Never throws — returns GENERIC_ITEM for unrecognized classes.
- **DeviceDescription.java** — complete rewrite of parseXml() using namespace-aware DOM parser. New helpers: parseDeviceElement(), parseServicesFromDom(), parseIconsFromDom(), parseEmbeddedDevicesFromDom(), getChildText(), matchesLocalName(). manufacturer and modelName default to "Unknown" if missing. Added SLF4J logging for skipped malformed elements.
- **ContentBrowserPanel.java** — added TEXT_ITEM and GENERIC_ITEM cases to typeIcon() switch expression

### Test Coverage
- **New tests added**: 51
  - SoapMessageTest: 5 new tests (XML-escaped DIDL-Lite in Result, CDATA-wrapped Result, SOAP-ENV prefix for response/fault/request)
  - DidlLiteParserTest: 8 new tests (MiniDLNA storageFolder, Plex musicAlbum/videoItem.movie, multiple `<res>` elements, genre containers + bare object.item, empty/blank/malformed XML, WMP playlistContainer/audioBroadcast/textItem, special characters in titles)
  - ContentItemTypeTest: 38 new parameterized tests (all container sub-types, audio/video/image/text/playlist types, EPG types, null/blank/unknown fallback, round-trip verification)
- **Total upnp tests**: 248 (all passing)
- **Total project-wide tests**: 1937 (all passing, no regressions)

---

## Commit: Dark theme redesign, media metadata display, and DnD visual fixes (2026-06-25)

### Original Request
> "add real playback support to built-in player for video, sound, and images. In MCC application check why drag'n'drop is not visually supported and does not work. re-design swing-based application to same look'n'feel as current web variant and also same layout."
> "note: display metadata for selected media file"

### Reformulated Requirements
1. Redesign Swing MCC to match web variant look and feel: dark theme (#0f172a body, #1e293b panels, #334155 borders, #e2e8f0 text, #60a5fa accent)
2. Adopt same three-column flat layout as web variant: fixed-width device panel (left), flexible content browser (center), now-playing + controls + local player (right)
3. Replace JSplitPanes with flat GridBagLayout panels separated by 1px dividers
4. Create centralized DarkTheme utility for consistent styling across all components
5. Add real image display: load images via ImageIO.read(URL) with aspect-ratio-preserving bilinear scaling
6. Add real audio playback: javax.sound.sampled for WAV/AIFF; metadata-only panel for unsupported formats (MP3, FLAC, etc.)
7. Display metadata for video files: type icon, title, artist, duration, format — no video decoding
8. Fix drag-and-drop visual feedback: ensure drop zones highlight with themed accent colors
9. Add explicit contentTable.setDropMode(DropMode.ON) to fix table-level DnD
10. Custom circular playback buttons with anti-aliased rendering and hover effects
11. Dark-themed tabbed pane with accent-colored active tab underline
12. Device list with emoji icons and selection highlighting (green left border)
13. Header bar with title and "Connected" badge; footer with "Lego Flow MCC" and status bar

### Final Design Decisions
- **DarkTheme.java**: centralized utility with 13 color constants matching web CSS, UIManager defaults for all standard Swing component types, factory methods for circle buttons, drop zones, styled tables/trees, progress bars, volume sliders
- **Three-column layout**: GridBagLayout with explicit 1px separator panels (BORDER color) between columns; left column 250px fixed, center column flex, right column 300px fixed with internal GridBagLayout for nowPlaying (flex) + controls (preferred) + local player (160px)
- **Cross-platform LAF**: switched from system LAF to `UIManager.getCrossPlatformLookAndFeelClassName()` to ensure DarkTheme UIManager defaults apply consistently across platforms
- **LocalPlaybackEngine strategy**: images get real display (ImageIO → custom paintComponent with bilinear interpolation), WAV/AIFF get javax.sound.sampled playback with metadata, unsupported audio/video show metadata panel (emoji icon 64pt, title 18pt, artist 14pt, duration+format 12pt)
- **DnD fix**: added explicit `contentTable.setDropMode(DropMode.ON)` in ContentBrowserPanel; visual feedback updated to use DarkTheme accent/success colors
- **Circular buttons**: custom paintComponent with anti-aliased oval fill, hover detection, 40x40 standard / 32x32 small sizes

### Implementation Details
- **DarkTheme.java** — NEW: 13 color constants (BODY_BG, PANEL_BG, BORDER, TEXT, SECONDARY_TEXT, MUTED_TEXT, HOVER_BG, SELECTED_BG, ACCENT, SUCCESS, WARNING, ERROR, HEADER_BG); `apply()` sets UIManager defaults; factory methods: `createCircleButton()`, `createSmallCircleButton()`, `createDropZone()`, `panelBorder()`, `styleTable()`, `styleTree()`, `createProgressBar()`, `createVolumeSlider()`
- **MediaControlCenter.java** — REWRITTEN: three-column flat layout with GridBagLayout, header (title + Connected badge), footer (Lego Flow MCC + StatusBar), 1px separators, dark themed menu bar
- **LocalPlaybackEngine.java** — REWRITTEN: real image display via ImageIO with aspect-ratio scaling, javax.sound.sampled for WAV/AIFF, metadata panels for unsupported formats, emoji type icons (🎵🎬🖼️), no-media placeholder
- **NowPlayingPanel.java** — REWRITTEN: gradient album art (#1e3a5f→#312e81→#581c87), dark progress bar with seek-on-click, state-colored transport info (SUCCESS=PLAYING, WARNING=PAUSED, MUTED_TEXT=STOPPED)
- **PlaybackControlPanel.java** — REWRITTEN: circular buttons (⏮⏪▶/⏸⏹⏩⏭), dark themed volume slider with numeric label, mute toggle (🔊/🔇)
- **DeviceListPanel.java** — REWRITTEN: custom DarkTabbedPaneUI with ACCENT underline, tab labels with counts, emoji device icons (💾🔊🌐📡), SELECTED_BG with green left border
- **ContentBrowserPanel.java** — REWRITTEN: dark styled table/tree, emoji type icons (📁🎵🎬🖼📄📝), explicit setDropMode(DropMode.ON), dark breadcrumbs with " › " separator
- **StatusBar.java** — REWRITTEN: SUCCESS/ERROR colored connection status
- **DeviceDetailsPanel.java** — REWRITTEN: dark themed with DarkTheme.panelBorder() and styleTable()
- **DevicePropertiesDialog.java** — REWRITTEN: dark themed dialog
- **MediaControlCenterApp.java** — switched to cross-platform LAF, added DarkTheme.apply()

### Test Coverage
- All 248 existing upnp tests pass (no regressions)
- All 1937 project-wide tests pass (no regressions)
- UI changes are visual; verified via clean compilation of all 12 files

---

## Commit: `TBD` — Complex DLNA Devices, Media Proxy, Browser Playback, Swing Tree DnD (2026-06-25)

### Original Request
> "commit. then check if can use DLNA specifications to support smart TV-based media server and/or renderer. add support for complex UPnP/DLNA devices. check if can play media files in web variant from dlna sources and provide switching from 'local' to 'browser' playback. if manageable, use same approach in swing application or, probably, check Java Media Framework or other libraries for adding built-in playback support both for swing and web versions."
> "on web UI: separate scrolling of devices, device content and player areas. in swing mcc - add drag'n'drop from tree also."

### Reformulated Requirements
1. Support complex UPnP/DLNA devices (smart TVs) that expose both MediaServer and MediaRenderer services in a single device description
2. Register embedded devices found in UPnP device description XML
3. Expand DLNA media format profiles (GIF, FLAC, WAV, WMA, OGG, AAC, AVC HD, MPEG-TS, AVI, WMV)
4. Add DLNA protocol info convenience methods (streaming flags, byte-seek/time-seek support)
5. Add PrepareForConnection and ConnectionComplete to ConnectionManagerService for DLNA compliance
6. Create media proxy handler to stream DLNA content to browser (Range request support)
7. Add HTML5 browser-based playback mode with audio/video/img elements using proxy URLs
8. Add playback mode toggle (Renderer vs Browser) in web MCC right column
9. Add MP3 and FLAC audio codec dependencies (mp3spi, tritonus-share, jflac-codec)
10. Make web UI columns scroll independently (devices, content browser, player areas)
11. Add drag-and-drop from JTree in Swing MCC (not just from JTable)

### Final Design Decisions
- **Complex device registration**: `ControlPoint.registerAdditionalServices()` checks all service types in device description regardless of declared device type; devices with both ContentDirectory and AVTransport get registered in both serverCache and rendererCache
- **Embedded device support**: `ControlPoint.registerEmbeddedDevices()` iterates `description.embeddedDevices()` and classifies/registers each embedded device independently
- **Media proxy pattern**: `MccMediaProxyHandler` proxies DLNA content to browser via HTTP; supports both direct URL streaming (`/api/media/stream?url=...&mime=...`) and item-based streaming (`/api/servers/{udn}/stream/{itemId}`); forwards Range headers for partial content (206)
- **Browser playback**: `BrowserPlayerPanel` React component uses HTML5 `<audio>`, `<video>`, `<img>` elements with proxy URLs; playback mode state toggles between renderer and browser panels
- **Independent scrolling**: Fixed `height: 100vh` on `.app` with `overflow: hidden` on `html, body`; `min-height: 0` on flex children to enable proper scroll containment; `overflow-y: auto` on scrollable panels
- **Tree DnD**: `ContentTreeNode` now stores the full `ContentItem`; `TreeContentTransferHandler` creates `ContentItemTransferable` from selected non-container tree nodes
- **Audio codecs**: mp3spi/tritonus-share/jflac-codec added as Maven dependencies — javax.sound.sampled SPI providers auto-register on classpath, enabling MP3 and FLAC playback without code changes

### Implementation Details
- **ControlPoint.java** — MODIFIED: added `registerAdditionalServices()` and `registerEmbeddedDevices()` in `fetchAndRegisterDevice()`
- **DlnaMediaFormat.java** — MODIFIED: added 14 new DLNA profiles (GIF, FLAC, WAV, WMA_BASE, WMA_FULL, OGG, AAC_ADTS, AVC_MP4_HP_HD, AVC_MP4_MP_HD, AVC_MKV_MP_HD, MPEG_TS_HD_NA, AVI, WMV_BASE); case-insensitive profile name lookup
- **DlnaProtocolInfo.java** — MODIFIED: added `httpGetStreaming()`, `httpGetSimple()`, `supportsByteSeek()`, `supportsTimeSeek()` convenience methods
- **ConnectionManagerService.java** — MODIFIED: added `prepareForConnection()` and `connectionComplete()` methods with SCPD XML
- **MccMediaProxyHandler.java** — NEW: HTTP handler that proxies DLNA media to browser with Range request support; uses `java.net.http.HttpClient` with `transferMode.dlna.org: Streaming` header
- **MccApiRouter.java** — MODIFIED: wired MccMediaProxyHandler for `/api/media/stream` and `/api/servers/{udn}/stream/{itemId}` routes
- **MccJsonSerializer.java** — MODIFIED: added `mimeType` field to content item JSON serialization
- **MccReactApp.java** — MODIFIED: added `BrowserPlayerPanel` component, playback mode toggle (Renderer/Browser), independent column scrolling via CSS height/overflow fixes
- **ContentTreeModel.java** — MODIFIED: `ContentTreeNode` now stores full `ContentItem` reference; 4-arg constructor added
- **ContentBrowserPanel.java** — MODIFIED: added `TreeContentTransferHandler` for tree drag-and-drop; tree `setDragEnabled(true)` and custom transfer handler
- **pom.xml** (root) — MODIFIED: added mp3spi 1.9.5.4, tritonus-share 0.3.7.4, jflac-codec 1.5.2 to `<dependencyManagement>`
- **upnp/pom.xml** — MODIFIED: added mp3spi, tritonus-share, jflac-codec dependencies

### Test Coverage
- All 248 existing upnp tests pass (no regressions)
- Compilation verified: `mvn compile -pl upnp -am` succeeds clean

---

## Commit: `pending` - Unrecognized Device Category and Error Display (2026-06-25)

### Original Request
> "now previously visible TV device there's no TV visible. check how DLNA devices are handled. add to both apps 'unrecognized' category (after 'all') to list devices that caused problems. in properties area display related error/errors and actual response texts."

### Reformulated Requirements
1. Investigate why TV devices disappear from discovery — fix silent exception swallowing in device registration
2. Add HTML void element sanitization to `DeviceDescription` parser (same as DidlLiteParser)
3. Track devices that fail during discovery with error messages and raw response text
4. Add "Unrecognized" tab to both web (React) and Swing MCC apps, after "All" tab
5. Display error details (error message + raw HTTP response) when an unrecognized device is selected
6. Failed devices cleared on refresh so they get retried

### Final Design Decisions
- **FailedDevice record**: `ControlPoint.FailedDevice(udn, location, errorMessage, responseText, timestamp)` stored in `failedDeviceCache` ConcurrentHashMap
- **Protected registration**: `registerAdditionalServices()` and `registerEmbeddedDevices()` each wrapped in individual try-catch — exceptions no longer prevent `notifyDeviceAdded()`
- **DeviceDescription sanitization**: Same HTML void element regex as DidlLiteParser applied before XML parsing
- **REST API**: `GET /api/devices/unrecognized` endpoint returns JSON array of failed devices
- **React UI**: 4th "Unrecognized" tab with warning-amber styling; `FailedDeviceDetailsPanel` component shows UDN, location, timestamp, error in red box, response text in monospace pre block
- **Swing UI**: 4th "Unrecognized" tab with `FailedDeviceCellRenderer` (warning icon + error hint); `DeviceDetailsPanel.showFailedDevice()` shows error text area and response XML text area

### Implementation Details
- **ControlPoint.java** — MODIFIED: added `FailedDevice` record, `failedDeviceCache`, `getFailedDevices()`; protected `registerAdditionalServices()`/`registerEmbeddedDevices()` in try-catch; skip failed devices on re-discovery; clear on refresh/stop
- **DeviceDescription.java** — MODIFIED: added `sanitizeXml()` for HTML void element handling in device description XML
- **MccDeviceHandler.java** — MODIFIED: added `listFailedDevices()` handler
- **MccJsonSerializer.java** — MODIFIED: added `failedDevicesToJson()` method
- **MccApiRouter.java** — MODIFIED: added `/api/devices/unrecognized` route; excluded from dynamic dispatch
- **MccReactApp.java** — MODIFIED: added `FailedDeviceDetailsPanel` component; added "Unrecognized" tab to DevicePanel; added `failedDevices`/`selectedFailedDevice` state in App; CSS for error display
- **DeviceListPanel.java** — MODIFIED: added 4th "Unrecognized" tab with `FailedDeviceCellRenderer`; added `failedDeviceSelectionListeners`; refresh updates failed device list
- **DeviceDetailsPanel.java** — MODIFIED: added `CARD_FAILED` with error/response text areas; added `showFailedDevice()` method
- **MediaControlCenter.java** — MODIFIED: wired `addFailedDeviceSelectionListener` to show failed device details

### Test Coverage
- All 251 upnp tests pass (3 new from previous DidlLiteParser commit included)
- Compilation verified: `mvn compile -pl upnp -am` succeeds clean

---

## Commit: `pending` - XML Sanitizer Rewrite, UPnP Message Logging, Startup Fix (2026-06-25)

### Original Request
> "check parsing and try to avoid regex since it fails regularly again: [MCC Diagnostic] Browse failed for container '0' on server 'NASC14404': The element type "img" must be terminated by the matching end-tag "</img>"."
> "add button to enable upnp messages logging so It could be reviewed when I report on errors. I'll run apps and you will check messages for problems. also notice that now listing of media server content does not work again (probably due to parsing issues). check why swing application hangs on startup: probably, it should do upnp scanning in background not affecting UI."

### Reformulated Requirements
1. Replace regex-based XML sanitizer with a character-level scanner that handles quoted attributes containing `>` and case-insensitive tags
2. Add centralized UPnP protocol message logging (SSDP, HTTP, SOAP) with enable/disable toggle
3. Add logging UI to both React web app and Swing MCC app with live updates
4. Fix Swing app hanging on startup by moving UPnP scanning to a background thread
5. Expose log REST API endpoints for the web app

### Final Design Decisions
- **XmlSanitizer**: Character-level scanner replaces regex. Tracks quoted regions (single/double quotes) when scanning for tag boundaries. Handles all 14 HTML void elements case-insensitively. Skips already self-closed tags. Both `DidlLiteParser` and `DeviceDescription` delegate to `XmlSanitizer.sanitize(xml)`
- **UpnpMessageLog**: Central collector with `LogEntry` record (timestamp, direction, protocol, summary, body). CopyOnWriteArrayList for thread-safe listener notification. Max 2000 entries with auto-trim. AtomicBoolean for enable/disable
- **ControlPoint logging**: SSDP events (NOTIFY alive/byebye, M-SEARCH responses), HTTP GET for device descriptions, SOAP actions (outgoing requests with args, incoming success/fault/error) all logged when enabled
- **DeviceProxy logging**: `messageLog` field set via package-private setter; SOAP action invoke logs request/response/fault/error
- **Swing startup fix**: `MediaControlCenterApp.launch()` creates UI on EDT immediately, then runs `controlPoint.start()`, device creation, and refresh in a `SwingWorker` background thread. Removed duplicate SwingWorker from `MediaControlCenter` constructor
- **Swing log UI**: "Diagnostics" menu with checkbox toggle, "Show Log Window" opens floating JFrame with dark-themed text area, live updates via listener, Clear/Copy All buttons
- **React log UI**: Header buttons for toggle (green when active) and show/hide; bottom collapsible panel with entry list showing direction (outgoing=amber, incoming=cyan), protocol, summary, expandable body; 2s polling when visible+enabled
- **REST API**: `GET /api/log`, `POST /api/log/enable`, `POST /api/log/disable`, `POST /api/log/clear`

### Implementation Details
- **XmlSanitizer.java** — NEW: character-level scanner with `sanitize()`, `findTagEnd()`, `skipQuoted()`, `VOID_ELEMENTS` set
- **DidlLiteParser.java** — MODIFIED: `sanitizeXml()` delegates to `XmlSanitizer.sanitize(xml)`
- **DeviceDescription.java** — MODIFIED: `sanitizeXml()` delegates to `XmlSanitizer.sanitize(xml)`
- **UpnpMessageLog.java** — NEW: centralized protocol message logger with enable/disable, max 2000 entries, listener support
- **ControlPoint.java** — MODIFIED: added `messageLog` field and getter; SSDP/HTTP/registration logging; wires `messageLog` to all proxies
- **DeviceProxy.java** — MODIFIED: added `messageLog` field/setter; SOAP action logging in `invokeAction()`
- **MediaControlCenterApp.java** — MODIFIED: moved all network I/O to SwingWorker background thread
- **MediaControlCenter.java** — MODIFIED: removed duplicate SwingWorker from constructor; added "Diagnostics" menu with log toggle/window/clear; `showLogWindow()` with live-updating text area
- **StatusBar.java** — MODIFIED: added `setStatus(String)` method for transient status messages
- **MccApiRouter.java** — MODIFIED: added 4 log REST endpoints and handler methods; `jsonEscape()` utility
- **MccReactApp.java** — MODIFIED: added log state/functions/useEffect/header buttons/log panel component; CSS for log panel

### Test Coverage
- All 251 upnp tests pass (no regressions)
- Compilation verified: `mvn compile -pl upnp -am` succeeds clean

---

## Commit: `c9e9271` - Fix streaming media proxy, device deduplication, and version-agnostic device type matching (2026-06-25)

### Original Request
> "wep mcc does not see same devices as swing mcc. 8 vs 10. use common MCC UPnP/DLNA layer for both (swing's variant seems a little better) if not yet. LG TV is not recognized. Actually on 1st run found 10 devices, but later 8, later on - 12 etc (LG is dupliated...). I enabled logging and tried to play media file on TV. check logs what is wrong with communication."
> "it looks like html5 player loads video instead of playing in stream mode. check if can do it streaming."

### Reformulated Requirements
1. Fix device count inconsistency between web MCC and Swing MCC (8 vs 10 vs 12 devices)
2. Fix LG TV not recognized as MediaRenderer (advertises as version 2/3, not just 1)
3. Fix device duplication caused by race condition in concurrent virtual thread discovery
4. Fix HTML5 player loading entire media files into memory instead of streaming
5. Handle UDN mismatch between SSDP-extracted and description XML UDN

### Final Design Decisions
- **Version-agnostic device type matching**: replaced exact `switch` on device type URN with prefix-based `isMediaServer()`/`isMediaRenderer()` methods using `startsWith("urn:schemas-upnp-org:device:MediaServer:")` — handles all version suffixes (:1, :2, :3, etc.)
- **Atomic pending-fetch guard**: added `Set<String> pendingFetches = ConcurrentHashMap.newKeySet()` with atomic `add()` check to prevent duplicate concurrent fetches for the same UDN across virtual threads
- **UDN alias registration**: when SSDP-extracted UDN differs from description XML UDN, proxy is registered under both keys in `deviceCache` so future SSDP events are properly deduped
- **Streaming media proxy**: switched `MccMediaProxyHandler.proxyStream()` from `BodyHandlers.ofByteArray()` to `BodyHandlers.ofInputStream()` — upstream response body is piped directly to the browser without buffering entire media file in memory
- **HttpMessage streaming body**: added `InputStream bodyStream` and `setBodyStream()`/`getBodyStream()`/`hasStreamBody()` to `HttpMessage` base class
- **HttpProtocolCodec headers-only serialization**: added `serializeResponseHeaders()` for streaming responses where body is piped separately
- **MccWebServer dual-path response writing**: `handleConnection()` detects `hasStreamBody()` and either pipes the InputStream directly or serializes the buffered ByteBuffer body
- **Device deduplication in getDevices()**: uses `LinkedHashSet` to deduplicate when same proxy is registered under multiple UDN keys

### Implementation Details
- **HttpMessage.java** — MODIFIED: added `bodyStream`, `bodyStreamLength` fields; `setBodyStream()`, `getBodyStream()`, `getBodyStreamLength()`, `hasStreamBody()` methods
- **HttpProtocolCodec.java** — MODIFIED: added `serializeResponseHeaders()` returning only status line + headers as `byte[]`
- **ControlPoint.java** — MODIFIED: `pendingFetches` set; atomic guard in `handleDeviceDiscovered()`/`handleSearchResponse()`; UDN alias registration; `isMediaServer()`/`isMediaRenderer()` prefix matching; `getDevices()` deduplication; `stop()`/`refresh()` clear `pendingFetches`
- **MccMediaProxyHandler.java** — MODIFIED: `proxyStream()` uses `BodyHandlers.ofInputStream()`; `response.setBodyStream()` instead of `setBody(ByteBuffer.wrap(body))`
- **MccWebServer.java** — MODIFIED: `handleConnection()` split into streaming vs buffered response paths

### Test Coverage
- All 251 upnp tests pass (no regressions)
- Compilation verified: `mvn clean compile -pl upnp -am` succeeds

---

## Commit: (current) - Fix pendingFetches leak and improve error diagnostics (2026-06-25)

### Original Request
> "only simulated devices are listed now. all the rest is broken. in web app no response from server at all."

### Reformulated Requirements
1. Fix `pendingFetches` memory leak where resolved UDN was added but never removed
2. Fix device removal not cleaning alias entries when SSDP UDN differs from description UDN
3. Add diagnostic logging for `NoSuchMethodError`/`NoClassDefFoundError` in web server to help diagnose stale class file issues

### Final Design Decisions
- **pendingFetches leak fix**: removed `pendingFetches.add(resolvedUdn)` when SSDP UDN differs from description UDN. The `deviceCache.put(resolvedUdn, proxy)` is sufficient because discovery flow checks `deviceCache.containsKey()` before `pendingFetches`
- **Thorough device removal**: `removeDevice()` now uses `entrySet().removeIf()` to remove ALL cache entries pointing to the same proxy object (identity comparison), handling UDN alias entries properly
- **Stale class diagnostics**: `handleConnection()` now catches `NoSuchMethodError`/`NoClassDefFoundError` separately and logs at ERROR level with advice to run `mvn clean compile` from root. Previously these were caught as generic `Exception` and logged at WARN level, making the root cause hard to identify

### Implementation Details
- **ControlPoint.java** — MODIFIED: removed `pendingFetches.add(resolvedUdn)` in `fetchAndRegisterDevice()`; `removeDevice()` now removes all alias entries via `removeIf()`
- **MccWebServer.java** — MODIFIED: added catch block for `NoSuchMethodError | NoClassDefFoundError` with ERROR-level diagnostic message

### Test Coverage
- All 251 upnp tests pass (no regressions)

---

## Commit: Web & Swing Media Playback Enhancements (2026-06-26)

### Original Request
> "in web app video started to work (but no sound), music plays with sound. images are not visualized. in swing app videos and music are not played. images are visualized by demo renderer. add to we ui support fo expanding video to expandto fill area of content browser + renderers and collpse back to original view. add volume control to media player as there's non at the moment. check why images are not shown even by local player. in swing app check why even music is not played. for any selection of unsupported media there should be a message clarifying that it is not supported and for supported - clarifying which components ensure support (like library, framework, etc.). this info should be in some status line at the bottom."

### Reformulated Requirements
1. Fix web video having no sound (browser autoPlay policy blocks audio on autoplay videos)
2. Fix web images not visualized (empty Content-Type when mime query param is empty string)
3. Add expand/collapse for video/images to fill the content browser + renderers area
4. Add volume control to the web browser media player
5. Fix Swing app music not playing on JDK 25 (SPI providers not auto-discovered from classpath jars)
6. Add media support info status line showing which library/framework provides support or "not supported" message
7. Wire media support info to both web UI footer and Swing StatusBar

### Final Design Decisions
- **Proxy Content-Type resolution**: Multi-level fallback: (1) caller-supplied mime if it's a real type (not blank, `*`, or `application/octet-stream`), (2) upstream response Content-Type header, (3) inferred from URL file extension, (4) fallback `application/octet-stream`. This fixes images, video sound, and all media types where DLNA servers report `*` or no contentFormat
- **Video sound**: Removed `autoPlay` from `<video>`, added `preload="auto"` so browser loads metadata/audio tracks immediately; user clicks play via native controls which satisfies autoPlay policy. Kept `autoPlay` on `<audio>`
- **Expand/collapse**: BrowserPlayerPanel gets `expanded` state prop; when expanded, uses CSS absolute positioning to overlay the entire `app-main` area. Expand button shown only for video and image items
- **Volume control**: Added `useRef` for media element, local `volume`/`muted` state, and a slider + mute button below the media element
- **JDK 25 SPI fix**: Explicit `Class.forName()` instantiation of MP3/FLAC SPI providers. `getAudioInputStream()` tries AudioSystem → explicit MP3 → explicit FLAC. Audio stream opened via `HttpURLConnection` with DLNA `transferMode.dlna.org: Streaming` header
- **Media support info**: `LocalPlaybackEngine.describeMediaSupport()` returns human-readable strings per media type. `mediaSupportInfoListener` callback fires to StatusBar. Web UI computes support text in BrowserPlayerPanel and displays in footer

### Implementation Details
- **LocalPlaybackEngine.java** — MODIFIED: `showUnsupportedAudioPanel(item, supportInfo)`, `fireMediaSupportInfo()`, `setMediaSupportInfoListener()`, support info in image/video handlers, `openMediaStream()` with DLNA HTTP headers, error logging to stderr
- **StatusBar.java** — MODIFIED: added `mediaSupportLabel` and `setMediaSupportInfo()` method
- **MediaControlCenter.java** — MODIFIED: wired `mediaSupportInfoListener` from engine to status bar
- **MccMediaProxyHandler.java** — MODIFIED: `resolveEffectiveMime()` multi-level Content-Type fallback, `inferMimeFromUrl()` for 25+ file extensions, fixed empty mime handling
- **MccReactApp.java** — MODIFIED: BrowserPlayerPanel rewritten with expand/collapse, volume control, removed autoPlay from video, added `preload="auto"`, media support text in footer

### Additional Fixes (second iteration)
- **Double URL decoding bug**: `streamByUrl()` was calling `URLDecoder.decode()` on a value already decoded by `getQueryParams()`, corrupting URLs with `%` characters. Removed redundant decode
- **CORS headers**: Added `Range` to `access-control-allow-headers`; added `access-control-expose-headers` with `Content-Range, Accept-Ranges, Content-Length, Content-Type` so browser media elements can read them
- **Swing BufferedInputStream mark/reset corruption**: FLAC SPI reader consumed past the 8KB mark buffer when probing non-FLAC files. Rewrote `getAudioInputStream()` to try extension-matched explicit provider FIRST with fresh streams, falling back to AudioSystem only for built-in formats (WAV/AIFF/AU) with 256KB mark buffer
- **MccMediaProxyTest.java** — NEW: 3 additional test cases for MIME resolution: `testStreamEmptyMimeUsesUpstreamContentType`, `testStreamStarMimeUsesUpstreamContentType`, `testStreamInfersMimeFromUrlExtension`

### Additional Fixes (third iteration)
- **Browser caching of old SPA code**: Added `Cache-Control: no-cache, no-store, must-revalidate` headers on HTML, JS, CSS responses. Added build-time timestamp `?v=` query parameter on `app.js` and `app.css` references in HTML to bust browser cache
- **Swing playback controls not wired to LocalPlaybackEngine**: PlaybackControlPanel delegated all commands (play/pause/stop/seek/volume/mute) to `MediaRendererProxy` via SOAP, but the demo renderer only simulates playback. Added `setLocalPlaybackEngine()` on PlaybackControlPanel and wired all transport/volume commands to also control the local engine
- **LocalPlaybackEngine volume/mute support**: Added `setVolume(int)`, `getVolume()`, `setMute(boolean)`, `isMuted()` and `applyVolumeToClip()` using `FloatControl.Type.MASTER_GAIN` on the active audio clip. Volume is applied when a new clip opens and when slider/mute changes
- **Diagnostic logging**: Added request/response logging in MccWebServer (method, URI, headers, status, stream info), added entry logging in `streamByUrl()` showing all parsed params
- **Error handlers on media elements**: Added `onError` handlers on `<img>`, `<video>`, `<audio>` elements in BrowserPlayerPanel to show visible error messages when media loading fails

### Test Coverage
- All 260 upnp tests pass (6 original proxy + 3 new MIME resolution tests)
- Test count: 260

---

## Commit: Fix DLNA Image Proxy — Transfer Mode Selection (2026-06-26)

### Original Request
> "web app is running: images loading fails: Loading... type=IMAGE_ITEM mime=image/jpeg | img FAILED"

### Reformulated Requirements
1. Diagnose why web app image proxy returns failure for IMAGE_ITEM content
2. Fix the root cause: DLNA servers return 406 Not Acceptable when `transferMode.dlna.org: Streaming` is used for image content
3. Use correct DLNA transfer mode: `Streaming` for audio/video, `Interactive` for images and other non-streaming content
4. Add tests verifying correct transfer mode selection

### Final Design Decisions
- **Root cause**: The media proxy hardcoded `transferMode.dlna.org: Streaming` header for ALL upstream requests. DLNA spec defines three transfer modes: `Streaming` (A/V), `Interactive` (images, text), `Background` (downloads). DLNA servers correctly reject image requests with `Streaming` mode via 406 Not Acceptable.
- **Fix**: Added `isStreamingContent(mimeType)` method that checks if MIME type starts with `audio/` or `video/`; all other types (including unknown) use appropriate transfer modes. Unknown types default to `Streaming` as a safe fallback for A/V content.
- **Approach**: Minimal, targeted fix in `proxyStream()` — the transfer mode is selected based on the caller-supplied MIME type before the upstream request is built.

### Implementation Details
- `MccMediaProxyHandler.java`: Added `isStreamingContent()` helper; `proxyStream()` now selects transfer mode based on MIME type; enhanced logging to include transfer mode
- `MccMediaProxyTest.java`: Added 2 tests verifying transfer mode header sent to upstream: `testStreamImageUsesInteractiveTransferMode`, `testStreamAudioUsesStreamingTransferMode`

### Test Coverage
- All 262 upnp tests pass (9 original proxy + 2 new transfer mode tests = 11 proxy tests)
- Test count: 262

---

## Commit: `pending` - Multi-interface SSDP discovery and network diagnostics (2026-07-05)

### Original Request
> "check why upnp demos do not see real devices any more. before refactoring it was fine."
> "probably, only wifi has actual network connection now, not ethernet. ensure all physical interfaces are used"
> "en0 probably is not connected - so do not expect it to work. just if any up running physical interface works - that is meaningful"

### Reformulated Requirements
1. UPnP demos must discover real devices on the local network (regression fix)
2. Interface selection must prefer physical LAN interfaces (`en*`, `eth*`, `wlan*`) over VPN tunnels (`utun*`)
3. All available physical interfaces must be tried, not just the first one
4. If no physical interface is found, fall back to any available up interface
5. Handle `NoRouteToHostException` gracefully when VPN captures the multicast route (224.0.0.0/4)
6. Log diagnostic information when SSDP multicast fails

### Root Cause Analysis
After VPN was activated, the system routing table captured the multicast route `224.0.0/4` via `utun4` (VPN tunnel). Even after VPN disconnection, the route retained the `!` (rejected) flag, preventing multicast packets from reaching any interface. Additionally:
- `findSuitableInterface()` returned only the FIRST matching interface, not all of them
- On multi-homed hosts, different physical interfaces may reach different subnets
- Corporate security software (Microsoft Defender Network Extension, BeyondTrust) can interfere with multicast routing
- `DatagramChannel` with `IP_MULTICAST_IF` does NOT override macOS routing table decisions

### Final Design Decisions
- **Multi-interface ControlPoint**: New `ControlPoint(List<NetworkInterface>)` constructor discovers devices on ALL specified interfaces simultaneously. Single-interface constructor preserved for backward compatibility.
- **MultiInterfaceSsdpService**: New class managing one `SsdpService` per interface, aggregating discovery events. Interfaces that fail to bind are logged and skipped; discovery continues on remaining ones.
- **`findAllPhysicalInterfaces()`**: Replaces `findSuitableInterface()` in both MCC demo apps. Returns ALL up, non-loopback, multicast-capable, IPv4-bearing physical interfaces. Falls back to non-physical interfaces if no physical ones are found.
- **Error-tolerant startup**: If SSDP fails on all interfaces, the control point starts in local-only mode (backward compatible). Per-interface failures are logged with helpful fix instructions.
- **NoRouteToHostException handling**: `SsdpService.search()` and `sendMessage()` catch `NoRouteToHostException` separately with diagnostic messages including the `sudo route add` fix command.

### Implementation Details
- **ControlPoint.java** — added `List<NetworkInterface> networkInterfaces` field, new `ControlPoint(List<NetworkInterface>)` constructor, multi-interface `start()` with per-interface error tolerance, `refresh()` handles both `ssdpService` and `multiSsdpService`, `closeSsdpService()` closes both
- **MultiInterfaceSsdpService.java** — new class: manages per-interface `SsdpService` instances, aggregates listeners, delegates `searchAll()`/`advertise()`/`sendByebye()` to all interfaces
- **MccWebApp.java** — replaced `findSuitableInterface()` with `findAllPhysicalInterfaces()` returning `List<NetworkInterface>`, uses `new ControlPoint(ifaces)`, `resolveHostAddress()` iterates all interfaces
- **MediaControlCenterApp.java** — same multi-interface changes as MccWebApp
- **SsdpService.java** — `search()` catches `NoRouteToHostException` with VPN-specific diagnostic, `sendMessage()` catches `NoRouteToHostException` with fix instructions

### Test Coverage
- All 412 UPnP tests pass (no regressions)
- All 8,136 project-wide tests pass
- MultiInterfaceSsdpService has 10 dedicated tests

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~20 min |
| Files created/modified | 5 |
| Lines added/removed | +180 / -30 |
| Tests added | 0 (total: 412) |

---

---

## Commit: ServiceGroup Integration for SsdpService (2026-07-07)

### Original Request
> "introduce in service module IOGroup based on NetIOGroup concept... use it e.g. in UpNP... add related demo all cases and update documentation/costs. also re-use idea of additional per-selector statistics."

### Reformulated Requirements
1. Create SsdpChannelHandler bridging ServiceGroup pipeline to SsdpService.processMessage()
2. Add opt-in ServiceGroup constructors to SsdpService (standalone mode preserved)
3. SsdpService.start() registers with ServiceGroup when available, falls back to blocking receive thread otherwise
4. Create SsdpServiceGroupTest with comprehensive coverage
5. Update documentation and test counts

### Final Design Decisions
- SsdpService ServiceGroup integration is opt-in via new constructors: `SsdpService(NetworkInterface, ServiceGroup)` and `SsdpService(NetworkInterface, int, ServiceGroup)` — existing constructors unchanged
- SsdpChannelHandler is a DatagramHandler that decodes UTF-8 from the datagram buffer, parses an SsdpMessage, and delegates to SsdpService.processMessage()
- SsdpService.start() branches: ServiceGroup mode registers the multicast channel + pipeline with the group (no blocking receive thread), standalone mode starts the blocking receive thread as before
- SsdpService gains `getServiceGroup()` accessor

### Implementation Details
- **SsdpChannelHandler.java** — NEW: DatagramHandler implementation bridging ServiceGroup pipeline events to SsdpService
- **SsdpService.java** — MODIFIED: added ServiceGroup field, two new constructors, ServiceGroup-aware start(), getServiceGroup() accessor
- **SsdpServiceGroupTest.java** — NEW: 6 tests covering ServiceGroup constructor, standalone fallback, handler datagram processing, pipeline integration, getServiceGroup accessor, start/stop lifecycle

### Test Coverage
- 6 new tests (SsdpServiceGroupTest)
- **Total upnp tests: 418** (was 412, +6 new)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~0 min |
| Files created/modified | 3 |
| Lines added/removed | ~150 / ~5 |
| Tests added | 6 (total: 418) |

---

## Commit: enforce_dpdf Phase 15 — SSDP transport branches: core seam, service branch, M-SEARCH responder, layered tests, A/B evaluation (2026-12-08)

### Context
`SsdpService` (the SSDP multicast core on the FIXED 239.255.255.250:1900)
was the module's only socket owner, self-hosted (blocking receive
virtual thread). Two gaps: no DP/DF/service transport branch (the legacy
`ServiceGroup` constructor is a different integration, not the effort's
`AbstractService` + `SelectableChannelManager` shape), and no M-SEARCH
responder — the core logged incoming M-SEARCH and never answered, so a
lego control point's `search()` could never get a 200 OK from a lego
device (UDA §1.5.2).

### Design
- **Core seam** — `SsdpDatagramSink` (`send(ByteBuffer, SocketAddress)`,
  the DNS/CoAP message-level seam shape); the socket-branch constructors
  default to the own-channel sink, the service branch wires
  `UdpDataChannel::sendTo`. Unstarted managed-core factory
  `SsdpService.forManagedChannel(iface[, ttl])` + `startMaintenance()`
  (the maintenance half of `start()` — the expiry purge, no channel
  open); a managed `start()` is refused. The M-SEARCH → 200 OK
  responder: a registered `DeviceIdentity` set (location/NT/USN/server/
  maxAge) matched against `ssdp:all`/NT/USN, unicast back to the request
  source; a new `SsdpEvent.SearchReceived` event makes M-SEARCHes
  observable (`ControlPoint` logs them).
- **Service branch** — `SsdpServiceService extends
  AbstractService<ByteBuffer, ByteBuffer>`: `MulticastDataChannel`
  bound to fixed wildcard:1900 (the service-module helper sets only
  SO_REUSEADDR; SO_REUSEPORT is set in `doConnect` for the
  two-services-per-host contract), `joinGroup(iface, group, ttl,
  loopback=true)`, sink = `mdc::sendTo`, the existing
  `SsdpChannelHandler` reused, strict STOPPED→STOPPED disconnect
  contract. Multi-interface = N single-interface services on the same
  manager. `ControlPoint` stays on the socket branch (public-API scope).
- **Kernel finding (probed directly, macOS/Darwin 25.6)** — a local
  unicast to (hostIp, 1900) is delivered to ONE of the co-located
  :1900 sockets (SO_REUSEPORT hash / first-bound under REUSEADDR-only);
  group delivery reaches EVERY joined :1900 socket. A same-host
  M-SEARCH response round trip is a kernel-delivery property, not a
  branch property: the L3 E2E asserts the deterministic request leg +
  the fixed-port coexistence contract; the 200 OK logic is covered at
  L1 (recording sink).

### Implementation Details
- **SsdpDatagramSink.java** — NEW: the transport-branch seam
- **SsdpService.java** — MODIFIED: seam + managed/unstarted mode +
  M-SEARCH responder + `SearchReceived`; `close()` channel-null-tolerant
- **SsdpEvent.java** — MODIFIED: `SearchReceived` variant (the
  `ControlPoint` sealed switch case added)
- **ssdp/service/SsdpServiceService.java** — NEW: the service branch
- **ControlPoint.java** — MODIFIED: the `SearchReceived` case

### Test Coverage
- L1 `SsdpServiceServiceTest` — 8 tests (builder surface, build-time
  core, pre-connect state)
- L1 `SsdpServiceTest.ManagedCore` — 11 tests (managed start()
  refusal, maintenance CAS, sink seam, 200 OK through a recording sink
  incl. unicast target and ST matching)
- L3 `SsdpServiceBranchE2ETest` — 6 tests (REAL multicast on the manager
  datapath, two services per host on fixed :1900, unique-per-run
  NT/USN): fixed-port coexistence, NOTIFY alive, M-SEARCH request
  delivery, non-matching-ST silence, byebye, strict double-disconnect
- A/B `TransportEvaluationTest` (tag `transport-eval`) — NOTIFY
  firehose A/B, sanity-only asserts
- **Total upnp tests: 459** (was 404)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~0 min |
| Files created/modified | 11 |
| Lines added/removed | ~1400 / ~30 |
| Tests added | 34 (total: 459) |

---

## Commit: TransportEvaluationTest environment gate (2026-12-09, D-34)

### Context
CI run 130410383915 failed the upnp suite on both non-ubuntu agents
for ENVIRONMENT reasons, not code reasons: the macOS agent threw
`NoRouteToHostException` from the first multicast SEND (a
multicast-capable interface with no multicast route — VPN/corporate
network, the exact condition the Network Diagnostics section documents)
and the Windows agent threw `UnsupportedOperationException` from the
`:1900` bind (`SO_REUSEPORT` is unsupported by Java on Windows). The
sibling `SsdpServiceBranchE2ETest` gates both conditions (skip);
`TransportEvaluationTest` had no gate and failed the platform builds
(5 failures on macos, 2 on windows).

### Change
- Setup gate in both eval tests (the `SsdpServiceBranchE2ETest`
  pattern): construction/`start()`/`connect()` failures — no
  multicast-capable IPv4 interface, `SO_REUSEPORT` unsupported,
  `:1900` bind or group-join refusal — abort via
  `Assumptions.assumeTrue(false, …)` (a skip, not a failure); the
  service-branch test tears the manager rig down before aborting.
- Multicast-EGRESS probe in `evaluate()`: one unparseable probe
  datagram to 239.255.255.250:1900 through the firehose channel before
  the warmup — catches the send-side case the setup gate cannot see
  (interface up, bind ok, no route). The full run sends ~5000 NOTIFYs,
  so the probe is negligible; real UPnP stacks ignore the unparseable
  payload.

### Verification
- `:lego-flow-upnp:test` 461/0 — on a healthy multicast loopback (this
  workstation) both gated evals RUN and pass (no false-skip); on a
  route-less / `SO_REUSEPORT`-less environment they abort as skips.
- Test count corrected 459 → 461 in AGENTS.md + README badge (the
  Phase 15 doc pass undercounted the suite — it was 461 then and is
  461 now; the CI logs confirm 461 in run 130410383915).

See root WIP.md D-34.

## Commit: Device-side completion — device HTTP host, server-side GENA, real SSDP advertising, content bytes (2026-12-13)

### Request

A stub audit of all 40 protocol modules found this module the only one with
hidden pseudo-implementations: `MediaServerDevice.start()`/`stop()` were
no-ops (a comment said SSDP registration "would be done via SsdpService
(created by other agent)"), `MediaRendererDevice.start()` was a no-op,
`getBaseUrl()` fabricated URLs nobody served, there was no device-side HTTP
host, and GENA existed only client-side (`GenaSubscriber`) — no event server,
no NOTIFY delivery. Requirement: complete the implementations with no hidden
"delayed" items, with wire-level tests.

### Changes

- **`GenaEventServer` (new, `gena` package)** — server-side GENA: one
  instance per service event endpoint. `handle(method, headers)` implements
  SUBSCRIBE (new: CALLBACK required, angle brackets stripped, issues
  `uuid:` SID + echoed TIMEOUT; with SID: renew, 412 on unknown SID),
  UNSUBSCRIBE (412 on unknown SID), 405 otherwise. `publish(vars)` sends an
  HTTP NOTIFY (JDK HttpClient custom verb) fire-and-forget on a virtual
  thread to every active subscription with per-subscription monotonic SEQ,
  `NTS: upnp:propchange`, and the `EventMessage.toXml()` body.
- **`UpnpDeviceHttpServer` (new, `device` package)** — the device-side HTTP
  host. Static GET resource map (description, SCPD documents, content bytes);
  SOAP control endpoints dispatched to a per-endpoint `SoapDispatcher` with
  UPnP fault mapping (unknown action → 401, invalid args → 402, malformed
  envelope → 400, faults answered HTTP 500 as real devices do); GENA
  SUBSCRIBE/UNSUBSCRIBE parsed raw (outside the `HttpMethod` enum) and routed
  to per-endpoint `GenaEventServer`s; all other traffic through the lego
  `HttpProtocolCodec`/router. Ephemeral-port capable; `Connection: close`,
  one request per connection, 30 s read timeout. Request reader must consume
  a body that is ALREADY buffered in the header-accumulation buffer
  (otherwise the first TCP chunk that carries part of the body stalls the
  connection for the full read timeout).
- **`MediaServerDevice`** — `start()` now brings up the device host, serves
  the description + both SCPDs, registers both control and both event
  endpoints, registers content resources with real URLs (fixing null
  `resourceUrl` in Browse results), and — with an injected `SsdpService` —
  advertises rootdevice (USN=UDN), device type, and both services (1800 s
  max-age). `stop()` sends a BYE-BYE per advertised identity, stops the host,
  closes the event servers. `addContent`/`removeContent` serve the content
  bytes and publish a `SystemUpdateID` GENA event.
- **`MediaRendererDevice`** — same pattern: host + 3 services
  (AVTransport/RenderingControl/ConnectionManager) + 3 event endpoints;
  playback events (sealed `PlaybackEvent`) and volume changes publish GENA
  events. `start()` wires a `PlaybackListener`, `stop()` removes it and keeps
  the AVTransport stop.
- **Local mode semantics**: `start()` without an injected `SsdpService`
  runs host-only (a WARN log, not a throw) — the in-process proxy contract
  (`MediaServerProxy(device)`/`MediaRendererProxy(device)`) and the demos
  are unchanged; LAN discovery is an explicit capability, not a hidden
  default.

### Verification

- New suites: `UpnpDeviceHttpServerTest` (14 — static/SOAP/GENA/404/lifecycle
  over loopback JDK HttpClient), `GenaEventServerTest` (11 — raw `handle()`
  contract + real NOTIFY delivery to a `com.sun.net.httpserver` callback),
  `MediaServerDeviceSsdpE2ETest` (4 — L3 over real multicast: discovery →
  Browse → content bytes, SCPD over the device host, GENA subscribe →
  publish → NOTIFY round trip with the real `GenaSubscriber`, BYE-BYE →
  ControlPoint forgets the device). D-38 scale (30 s latches, 120 s class
  backstop); unique per-run UDNs (the LAN carries a real UPnP stack).
- `MediaServerProxyTest`/`MediaRendererProxyTest` moved to ephemeral ports +
  `@AfterEach` teardown (fixed 8200/8300 bound leaked across runs).
- `:lego-flow-upnp:test` 519/0.

## Commit: Remote GENA transport events — MediaRendererProxy.subscribeTransportEvents over the wire (2026-12-13)

### Request

The same stub audit that found the device-side gaps also found the last one
on the client side: `MediaRendererProxy.subscribeTransportEvents` attached
the listener in-process for local devices and did NOTHING for remote ones
("For remote devices, GENA subscription would be set up here"). With the
device-side `GenaEventServer` now in place, the remote path can be real.

### Changes

- **`MediaRendererProxy`** — `subscribeTransportEvents(listener)` on a
  remote device now sets up a real GENA subscription: a lazily created
  per-proxy `GenaSubscriber` (callback host: loopback for same-host
  devices, this host's first up non-loopback IPv4 for remote devices —
  the callback must be reachable FROM the device) SUBSCRIBEs to BOTH the
  AVTransport and RenderingControl `eventSubURL`s from the device
  description (the device publishes transport state on one endpoint and
  volume/mute on the other — the local `addPlaybackListener` wires both,
  so the remote path must too). Incoming NOTIFYs (matched by SID) are
  mapped to `PlaybackEvent`s: entering PLAYING → `PlayStarted` (the
  device publishes CurrentURI with the start notification),
  PAUSED_PLAYBACK → `PlayPaused`, STOPPED → `PlayStopped` (stop and
  completed are indistinguishable in the NOTIFY payload — documented),
  position-only updates → `PositionChanged` (media duration fetched
  lazily via GetMediaInfo and cached — the NOTIFY carries none),
  CurrentVolume/CurrentMute → `VolumeChanged`.
  `unsubscribeTransportEvents(listener)` removes the listener and, on the
  last one, unsubscribes both endpoints and closes the callback server.
  A failed SUBSCRIBE closes the just-created subscriber (no leaked
  callback server). `DeviceProxy.resolveControlUrl` generalized to
  `resolveServiceUrl` (control + event URLs); `findService` now protected.
- **`MediaRendererDevice`** — the internal GENA publisher was wired to
  `avTransport` only, so volume/mute changes (fired by the RenderingControl)
  never reached GENA. The publisher now listens on BOTH services
  (start/stop/cleanup paths all updated).

### Verification

- New `MediaRendererProxyGenaTest` (4 wire tests against a real started
  `MediaRendererDevice`: wire Play → `PlayStarted`, wire SetVolume →
  `VolumeChanged`, wire Pause → `PlayPaused`, unsubscribe releases).
- `MediaRendererProxyRemoteTest.subscribeTransportEventsForARemoteDeviceIsANoOp`
  replaced — the old assertion encoded the no-op stub; the new test asserts
  the subscription fails LOUDLY against a non-GENA endpoint.
- `:lego-flow-upnp:test` 523/0.

## Commit: SSDP discovery no longer depends on one datagram — early re-advertisement, M-SEARCH answers, periodic CP re-scan (2026-12-14)

### Request

CI run 133157561680 (post-D-51) failed in `MediaServerDeviceSsdpE2ETest
.discoveryBrowseAndContentBytesRoundTrip` — the 30 s discovery latch
never fired. The same class had flaked locally a day earlier
(`genaSubscribePublishNotifyRoundTrip`, same latch). The rig's discovery
path was TWO one-shot signals with no retry on either side: the device's
single fire-and-forget NOTIFY on start, and the control point's single
M-SEARCH at start. Per-datagram multicast loss is normal (the sibling
`ControlPointSsdpE2ETest` documents it and advertises three times) — one
dropped datagram meant a guaranteed 30 s timeout. Worse, the production
devices could not recover either: `MediaServerDevice`/`MediaRendererDevice`
never called `SsdpService.registerDevice`, so their SSDP cores ANSWERED
NO M-SEARCH (UDA §1.5.2), and `SsdpService` had no periodic re-
advertisement at all (RFC 6331 §3.2 requires it) despite advertising
with `max-age: 1800`.

### Changes

- **`SsdpService`** — registering a `DeviceIdentity` now schedules a
  refresh: the first re-advertisement comes early (5 s — a fresh device
  is discoverable even when its first datagram is dropped), then settles
  into the `max-age/2` cadence (floor 30 s). Re-registering the same USN
  REPLACES the task (the predecessor is cancelled — no stacked timers).
  `unregisterDevice` and `sendByebye` cancel the refresh (a departed
  device must not re-advertise); `close()` clears the tasks.
- **`MediaServerDevice` / `MediaRendererDevice`** — register every
  advertised identity with the SSDP core on start (and unregister on
  stop): the cores now ANSWER matching M-SEARCHes (UDA §1.5.2 — the
  gap the `SsdpService` javadoc documented since 0.2.0: "a core with no
  registered identities answers nothing"), and the early re-
  advertisement runs.
- **`ControlPoint`** — a periodic M-SEARCH re-scan every 10 s while
  running (single- and multi-interface branches; a pure `searchAll` —
  deliberately NOT `refresh()`, whose cache-clearing would race
  in-flight description fetches by clearing their pending markers).
  A device that announces after the CP started, or whose NOTIFY was
  dropped, is discovered on the next scan; the CP's existing
  `SearchResponse → fetch → register` path completes the discovery.

### Verification

- New L1 `SsdpServiceTest.ManagedCore.registeredIdentityReadvertisesEarly`
  — the recording-sink seam captures the early re-advertisement
  (deterministic, no multicast needed).
- New L1 `SsdpServiceTest.ManagedCore.reRegisteringAnIdentityReplacesTheRefreshTask`
  — re-registration starts a fresh early-advertisement cycle (the
  replacement is observable via a shorter max-age on the second
  registration) instead of stacking a second timer.
- New L3 `ControlPointSsdpE2ETest.periodicRescanReissuesMsearch` — the
  device-side core counts two M-SEARCHes (initial + rescan) within 30 s
  over real multicast (the group-delivery leg — the reliable one; the
  200-OK response leg stays a documented kernel-delivery gap).
- `:lego-flow-upnp:test` 526/0 locally (524/0 CI-mode — the
  `transport-eval` class is CI-excluded); both real-multicast E2E
  classes (`ControlPointSsdpE2ETest` 12, `MediaServerDeviceSsdpE2ETest`
  4) green. Coverage 82.28 % LINE (CI-mode) — above the module's 82 %
  floor with the new refresh/rescan lines in.

## 2026-12-16: SO_REUSEPORT platform resilience + complete L3 E2E environment gates (CI run 134111499609)

### Background
CI run 134111499609 (a labelled PR run — the first in which the upnp L3 suites ran on the windows agent) exposed two environment failures the module's "measure or skip" contract did not cover. (1) windows (17 failures incl. the demos module): `SsdpService.openMulticastChannel` set `SO_REUSEPORT` unconditionally, which the Windows JDK does not expose (`UnsupportedOperationException: 'SO_REUSEPORT' not supported`) — every rig constructing a real `SsdpService`/`SsdpServiceService` failed. (2) macOS (18 failures incl. demos): the agent exposed a multicast-capable interface and the :1900 bind + group join succeeded, but no multicast route existed — the first SEND threw `NoRouteToHostException` mid-test and the latches/assertions failed. The documented gates covered interface presence and connect/bind refusal (`SsdpServiceBranchE2ETest` try/catch) and the eval's send side (`TransportEvaluationTest` egress probe), but not the `ControlPointSsdpE2ETest` / `MediaServerDeviceSsdpE2ETest` setups — and not the send side of any suite other than the eval.

### Changes
- **`SsdpService.openMulticastChannel`** (socket branch) and **`SsdpServiceService.doConnect`** (service branch): `SO_REUSEPORT` is now set best-effort — the `UnsupportedOperationException` from a platform that does not expose the option (Windows JDK) is caught and the channel proceeds with `SO_REUSEADDR` alone. A single service still binds the fixed :1900 there; a second co-located service gets a `BindException` — the honest signal that the environment cannot host two (the two-services-per-host contract is unchanged on supporting platforms).
- **`SsdpMulticastEnv`** (new shared test helper, `ssg.legoflow.upnp.ssdp`): `reusePortSupported()` — the setOption capability probe (false on the Windows JDK); `assumeMulticastEgress(iface)` — binds :1900 and sends one probe datagram to the group, aborting the test as a SKIP on a bind refusal (a foreign holder of the port) or a send failure (no multicast route).
- **`ControlPointSsdpE2ETest` / `MediaServerDeviceSsdpE2ETest`**: the setups now gate on REUSEPORT support + the egress probe before wiring the rig, and the pre-existing :1900 + group-join probe `SsdpService` is wrapped in the skip-on-failure try/catch (it was unguarded — a bind refusal there failed the test).
- **`SsdpServiceBranchE2ETest`**: the same two gates (its connect try/catch is retained for bind/group-join refusal).
- **`TransportEvaluationTest.firehoseChannel`**: no longer sets `SO_REUSEPORT` — the sender binds an ephemeral port and joins nothing, so the option only added a setOption failure surface on non-supporting platforms (the eval's egress probe is unchanged).

### Verification
- `:lego-flow-upnp:test --tests "*SsdpE2ETest" --tests "*SsdpServiceBranchE2ETest" --tests "*TransportEvaluationTest"` — 24/0 locally (macOS, multicast available: the gates pass and the resilient REUSEPORT path carries the two/three-socket rigs; 0 skipped). `:demos:test --tests "*DlnaDiscoveryDemoTest"` — 1/0.
- The windows/macOS agents cannot be reproduced locally; the skip conditions are the exact mechanisms observed in run 134111499609 (setOption UOE, NoRouteToHost on send) — the egress-probe pattern is the same one that turned run 130410383915's macOS regime into skips.

## 2026-12-16: SSDP L3 E2E discovery latches 30 s → 90 s (D-39 shape) — local 18-fork `mvn -T 1C` regime starved a discovery for its full budget

### Background
A local `mvn -T 1C clean install` (18 parallel forks) failed `iot/upnp` 1/526: `MediaServerDeviceSsdpE2ETest.scpddocumentServedOverTheDeviceHost` — the UDN discovery latch `await(30, SECONDS)` returned false after **30.03 s** while the sibling tests of the same class each discovered in ~200 ms (class total 30.20 s). The failure log rules out a broken fork (the siblings ran fine in the same class) and a single slow fetch (the ControlPoint's description fetch is bounded at 5 s — it is a bounded read inside the discovery path, not a budget consumer). Within the 30 s window the test had ~4 discovery opportunities (one-shot M-SEARCH at start + the 10 s periodic re-scan, plus the device's early-refresh NOTIFY and M-SEARCH answers); all of them lost/delayed for one full budget in that one instance — a transient anomaly window wider than the documented whole-JVM stall regime the 30 s scale was sized for. This is the D-38 flake list's `ssdp` regime meeting a heavier load than the ten CI runs (18 local forks vs 4 CI workers) — the D-39 precedent (db/mail 90 s latch over the contained 30 s reads) is the documented remedy.

### Changes
- **`MediaServerDeviceSsdpE2ETest`** (6 latches: 3 discovery, GENA delivery, added/removed), **`ControlPointSsdpE2ETest`** (10 latches), **`SsdpServiceBranchE2ETest`** (4 latches) — the positive-path discovery/delivery latches raised 30 s → 90 s; class backstops `@Timeout(90)` → `@Timeout(120)` (ControlPoint, SsdpServiceBranch; MediaServer was already 120 s). All three suites run the same `:1900` real-multicast regime, so the scale follows the class, per D-38's "follow the scale" rule. Fast-fail negative budgets and the 5 s description-fetch bound are untouched. The demos `DlnaDiscoveryDemoTest` is left at the 30 s scale — it never flaked (SKIPPED in the failing run; 1/0 in the green run) and its latches live in demo production code.
- Class headers + `iot/upnp/AGENTS.md` (L3 E2E lines) + root `AGENTS.md` D-38 bullet carry the new scale.

### Verification
- `:lego-flow-upnp:test --tests "*SsdpE2ETest" --tests "*SsdpServiceBranchE2ETest"` — 2 consecutive runs, 22/22 (12+4+6), 0 skipped (gates pass — multicast available), 0 failures.
- `:lego-flow-upnp:test` full module — 526/0.

## 2026-12-16: SSDP E2E window recovery — drive the reliable group-delivery NOTIFY leg (CI 134593700627 starved the 90 s latch)

### Background
CI run 134593700627 failed part c 1/524: `MediaServerDeviceSsdpE2ETest.genaSubscribePublishNotifyRoundTrip` — the discovery latch `await(90, SECONDS)` returned false after the FULL budget (STARTED 12:15:54.737 → FAILED 12:17:24.731) while the sibling tests of the same class discovered in ~200 ms. The previous entry's 30 s → 90 s scale change widened the budget but not the recovery: inside the window, after the start-time NOTIFYs and the t≈5 s early refresh (`SSDP_MAX_AGE = 1800` → refresh interval `max(30, 1800/2) = 900 s`), the ONLY remaining in-window path is the control point's M-SEARCH re-scan (10 s), answered with a 200 OK that is an UNSOLICITED UNICAST to (hostIp, 1900) — on the same host, the kernel delivers that unicast to ONE of the co-located :1900 sockets (probed on macOS; on Linux with SO_REUSEPORT the receive side hashes the tuple), so a window in which every group NOTIFY is dropped and the unicast lands on the device-side socket starves for the ENTIRE budget regardless of latch scale. Scaling the latch again would only turn a 90 s starve into a 300 s starve — the fix is structural: feed the window on the RELIABLE group-delivery NOTIFY leg (group delivery reaches EVERY joined :1900 socket; the sibling tests' ~200 ms discoveries are this leg working).

### Changes
- **`MediaServerDevice.reAdvertise()`** (new public seam): re-sends the NOTIFY ssdp:alive for every advertised identity — the group-delivery leg only; the identities stay registered for M-SEARCH answers (UDA §1.5.2). Idempotent; a no-op while stopped or without an injected `SsdpService`. The half-max-age refresh (900 s) stays spec-correct for a real device; the seam is for tighter cadences (a network change, a test discovery window).
- **`MediaServerDeviceSsdpE2ETest`**: a 5 s periodic `device.reAdvertise()` for the whole rig (daemon executor, shut down first in teardown; ticks after `stop()` are no-ops via the running gate) — discovery no longer depends on the start-time NOTIFYs surviving.
- **`ControlPointSsdpE2ETest`**: `announce()` now returns a 5 s periodic re-announce handle for its USN — the suite's device core has NO registered identities (it cannot answer M-SEARCH), so the periodic is its ONLY in-window recovery. The handle is cancelled before every phase that asserts the device is GONE: `udnMismatch...` (before `removeDevice`), `notifyByebye...` (before `sendByebye`), and `fetchFailure...` (before `refresh()` — with a bounded re-clear-until-stable drain, since an in-flight re-announce's failure record lands a few ms BEHIND the datagram, after the clear).
- **`SsdpServiceBranchE2ETest`**: per-test 5 s `periodicAnnounce()` for the two discovery-latch tests (gated on `isConnected`); the byebye test cancels the periodic + a 100 ms stabilization before `sendByebye` — its re-cache path is a bare datagram (no HTTP fetch), so a late alive could land under the `doesNotContainKey` assertion.
- The 90 s latches / 120 s class backstops (previous entry, D-38/D-39) are UNCHANGED — with the driven recovery they bound a genuinely broken multicast environment instead of a delivery-hashing lottery.

### Verification
- E2E classes — 22/22, 0 skipped, 0 failures; ×3 `--rerun` stress green.
- `:lego-flow-upnp:test` full module — 526/0, 0 skipped.
- Full local `mvn -T 1C clean install` (the 18-fork regime that first starved a discovery) — BUILD SUCCESS 5:46, upnp 526/0, zero failing modules.

## 2026-12-16: deterministic M-SEARCH response path in the SsdpService core (CI 134701147783 starved BOTH in-window legs)

### Background
CI run 134701147783 failed part c 2/524 (upnp), both in `MediaServerDeviceSsdpE2ETest` (`scpddocumentServedOverTheDeviceHost`, `genaSubscribePublishNotifyRoundTrip`) — the discovery latches starved their FULL 90 s budget at 15:32:56→15:35:48 (~172 s of group traffic lost on the machine, two consecutive full-budget starves) while `ControlPointSsdpE2ETest` 12/12 passed 29 s earlier and the next two `MediaServerDevice` tests passed immediately after. The previous entry's driven 5 s re-announce was firing THROUGHOUT the window (a normal action, the datagrams simply were not delivered) — a whole-machine multicast blackout no in-test recovery can feed. The second, structural defect the run exposed: the in-window M-SEARCH 200-OK leg that was supposed to backstop the group leg is itself machine-constant — the M-SEARCH egress is (hostIp, 1900) → the 200 OK unicast returns to (hostIp, 1900) → identical 4-tuple every time → under Linux SO_REUSEPORT receive-side hashing ONE socket always wins, and on the part-c machine the DEVICE-side socket won, so the search leg was dead for the whole run. With both legs structurally dependent, the run had no second path at all.

### Changes
- **`SsdpService.search()`** — the deterministic response path: the M-SEARCH goes out with an EPHEMERAL source port (RFC 6331 does not fix the source port) and the 200 OK answers are collected on a transient ephemeral-port `DatagramChannel` bound to that port — the unsolicited unicast lands on (hostIp, <ephemeral>), the SINGLE socket bound to that port, deterministically, instead of in the SO_REUSEPORT delivery lottery of the co-located :1900 sockets. The collector is pinned to the egress interface (`IP_MULTICAST_IF`) but NEVER joined to the group (macOS delivers stray group traffic to unjoined wildcard sockets — the receiver filters to `M_SEARCH_RESPONSE` only); its receive loop is `Selector.select(bounded-remaining)` on a non-blocking channel — a standalone probe (/tmp/ssdpprobe) proved JDK 25 / Darwin 25.6 ignores `SO_TIMEOUT` on a quiet `DatagramChannel.receive` (set returns 100, the read blocks indefinitely past the deadline). Fallback when the port cannot be opened (exhaustion): the legacy :1900 egress + sleep. Protocol-internal, not a branch transport change — both branches share the core.
- **`SsdpServiceBranchE2ETest`** — `testMsearchRequestReachesServiceBranchDevice` → `testMsearchRoundTripSameHost`: now asserts the FULL round trip (request-leg latch + `search(nt, 2)` returns exactly the device's 200 OK with the registered LOCATION/USN) — the leg is deterministic on every machine, so it is L3-testable (previously asserted request-leg only, 200 OK logic L1, because the response round trip was a kernel lottery).
- **`ControlPointSsdpE2ETest`** — real-LAN noise is FILTERED, not forbidden: with the deterministic path, real UPnP stacks on the LAN (the run's failure evidence registered the Archer AX1500 router next to the rig proxy) are RELIABLY discovered and legitimately share the CP's views — topology assertions filter the rig UDN out of the views (`rigDevices`), removal assertions assert UDN ABSENCE (a LAN device may legitimately remain). A starved discovery/byebye latch fails with the CP message-log state as the diagnostic (`expectLatch` — NOTIFY alive / M-SEARCH arm counts: group leg dead vs pipeline stuck); the message log is enabled for it.
- **`MediaServerDeviceSsdpE2ETest`** — the same `expectLatch` starve diagnostic on all five discovery/byebye latches (CP message log enabled in the rig).

### Verification
- `:lego-flow-upnp:test --rerun` — 526/0, 0 skipped (×5 consecutive runs this round, incl. the pre-fix 3-failure baseline: 2 search hangs → fixed by the Selector loop, 1 LAN size → fixed by the UDN filters).

## 2026-12-17: time-bounded failed-device retry backoff in ControlPoint (CI 135085157416 — both transport legs alive, the device unregistrable for the whole run)

### Background
CI run 135085157416 failed part c 1/524: `MediaServerDeviceSsdpE2ETest.genaSubscribePublishNotifyRoundTrip` — the discovery latch starved its FULL 90 s budget while the previous entry's starve diagnostic fired with "4 NOTIFY alive(s), 46 M-SEARCH arm(s) — NOTIFYs reached the CP but the description fetch/classify pipeline never registered the device". Both transport legs are demonstrably alive (NOTIFYs delivered; the 46 M-SEARCH arms ≈ the CP's own ~9 re-scans + real CI-LAN control-point searches), so the failure is INSIDE the description pipeline. The code path: one transient `fetchAndRegisterDevice` failure (a whole-machine stall outlasting the 5 s wall-clock description-fetch timeout — the documented 30 s–3 min stall regime on these runners) records `failedDeviceCache.put(udn, FailedDevice(…, timestamp))`; BOTH event guards (`handleDeviceDiscovered`, `handleSearchResponse`) skip on `failedDeviceCache.containsKey(udn)`, and the periodic re-scan is deliberately a pure `searchAll()` (a full `refresh()` would race in-flight fetches) that never clears the cache — so every later 5 s re-announce and M-SEARCH response for that UDN early-returns and the UDN is structurally unregistrable until a manual `refresh()` (the tests never call one). The deterministic M-SEARCH response path (previous entry) makes the trap more reachable: real UPnP stacks on the LAN are now RELIABLY discovered and their description fetches share the same 5 s budget over the real network. A second gap the run exposed: the diagnostic's 4/46 counts are WHOLE-LOG — they are all real-LAN devices' (the rig's USN is filtered nowhere) and prove nothing about the rig.

### Changes
- **`ControlPoint`** — the negative cache is time-bounded: `FAILED_RETRY_AFTER` (30 s, the D-38 scale) + `isFetchCoolingDown(udn)` (a failure record exists AND `now − FailedDevice.timestamp < backoff`); both event guards replace `failedDeviceCache.containsKey(udn)` with it. A genuinely dead device is still not re-fetched on every 5 s re-announce / 10 s re-scan (the retry storm), and a transient failure self-heals within the E2E 90 s discovery latch (the next SSDP event after the backoff retries the fetch; success removes the record via the existing `failedDeviceCache.remove`); `refresh()` keeps its immediate full clear. `failedRetryAfter()` is the package-private test seam; `handleSsdpEvent` became package-private so the unit tests drive the event pipeline directly (test-injection seam — the E2E suites exercise the real multicast path). `FailedDevice` is unchanged (the `timestamp` field predates this fix).
- **`ControlPointFailedRetryTest`** (new, 3): a failed fetch is NOT retried inside the backoff (two further driven events add no second "GET description" entry); the next event after the backoff retries and registers (fetch count 2, record cleared); `refresh()` lifts the backoff immediately. Drives `handleSsdpEvent` with `DeviceDiscovered` records; the fetch runs over loopback HTTP against a dead port (failure) or a self-started `HttpServer` (success).
- **`expectLatch` diagnostics, both L3 E2E suites** — now RIG-SPECIFIC: per rig UDN, "NOTIFY alive" entries containing it (the media suite additionally counts "M-SEARCH response" entries containing it — its device core HAS registered identities and answers the re-scan), total "GET description" attempts, and — the smoking gun — the rig's `FailedDevice` record (errorMessage @ location) from `getFailedDevices()`. Diagnosis branches: no leg delivered the rig (environment multicast dead / rig egress starved) → the rig's fetch FAILED (the 135085157416 mode, with the exact error) → a leg delivered it but a guard blocked the fetch → the fetch ran but classify/notify never registered. The LAN-wide counts stay as context. `MediaServerDeviceSsdpE2ETest` gains a separate `expectByebyeLatch` for the removal latch (rig-specific "NOTIFY byebye" counts — the discovery diagnostic was misdirected at a removal starve). The UDN-mismatch / byebye rigs filter on the ANNOUNCED UDN (the USN's UDN part — the negative-cache key), which is the SSDP UDN, not the description UDN the latch awaits.
- `iot/upnp/AGENTS.md` (ControlPoint bullet, both L3 E2E bullets, the new unit-test bullet, test count 526 → 529), `iot/upnp/doc/ARCHITECTURE.md` (Failed Device Tracking section), root `AGENTS.md` D-38 bullet (TWO → THREE structural fixes; the starve diagnostic is now rig-specific).

### Verification
- `:lego-flow-upnp:test` full module — 529/0, 0 skipped (local, UPnP-active LAN — the deterministic search path exercises real-device fetches for free).
- Both E2E suites (`MediaServerDeviceSsdpE2ETest` + `ControlPointSsdpE2ETest`, 16 tests) — 3 consecutive clean runs, 16/0 each, 0 skipped.
- `ControlPointFailedRetryTest` — 3/3.

## 2026-12-17: documentation re-scope — AGENTS.md strategic/tactical only; README.md carries the actualized overall info

### Background
The module's AGENTS.md had accumulated per-commit/volatile content — a total test count, per-suite counts, and per-run rationale with CI run numbers — duplicating what doc/ARCHITECTURE.md (design rationale) and this document (run history) already own, contrary to the new root documentation scoping convention (root AGENTS.md, Documentation Scoping).

### Flake-fix lesson (the five E2E fixes of 2026-12-16/17)
The five consecutive fixes (SO_REUSEPORT best-effort + full environment gates → discovery latches 30 s → 90 s → driven 5 s periodic re-announce → deterministic M-SEARCH response path → time-bounded failed-fetch backoff) cycled because each patched a SYMPTOM of an environmental coupling (real multicast + shared CI LAN + whole-JVM stalls + SO_REUSEPORT receive hashing + 5 s fetch timeout + unbounded negative cache) rather than the coupling itself. The convergence point: the pipeline logic is unit-drivable through the package-private `handleSsdpEvent` seam (`ControlPointFailedRetryTest` — no real multicast), and the L3 E2E suites stay thin (generous budgets, driven recovery, unique-per-run identities, rig-specific starve diagnostics). Forward rule (root AGENTS.md, Flake-Fix Discipline): the same module flaking more than twice in a short window means the test's environmental assumptions are wrong — stop patching and redesign the isolation before the next fix.

### Changes
- `AGENTS.md` — removed the test count, per-suite counts, and CI run narratives (kept: key interfaces, invariants, budget policy, suite names + the invariants they pin); the Transport Branches and Testing Practices bullets are trimmed to tactical content with pointers to doc/ARCHITECTURE.md for the rationale.
- `README.md` — Tests badge 523 → 529 (the badge is the count's home per the new convention); the Unrecognized-devices feature line states the time-bounded retry.
- `doc/ARCHITECTURE.md` — Failed Device Tracking: the CI run number is removed, the rationale stays distilled (both legs alive, the UDN parked); the transport-branch A/B rationale is unchanged (it was already the evidence home).

### Verification
- Docs-only change; `:lego-flow-upnp:test` unchanged (529/0 — the badge matches the suite).

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — the Key Interfaces `TransportState` bullet corrected: it is an ENUM of the AVTransport states (not a state-machine class).
- `README.md` — "30+ profiles" → "24 profiles" (`DlnaMediaFormat` has 24 constants).

## 2026-12-19: Deterministic branch-coverage lift — 82.61% → 84.22%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance): lift every module ≤ 82.2% above 82% with ≥ 0.5% headroom.
upnp is the module with the widest variance band (81.7–82.6 local/CI) because
its SSDP E2E classes (`SsdpServiceBranchE2ETest`, `ControlPointSsdpE2ETest`,
`MediaServerDeviceSsdpE2ETest`) cover lines that only exist in good-multicast
runs. Per the Flake-Fix Discipline the fix is to LIFT THE BASELINE with
deterministic tests so the E2E variance no longer crosses the floor — the
pure-logic lines below were never E2E-only, they were simply untested:

- `device/DeviceDescriptionTest` +7 — parseXml error arms (no `<device>`
  element, malformed XML), the friendlyName→deviceType fallback, the
  missing-fields service skip, the malformed-icon skip, embedded-device
  parse + malformed-embedded skip, and the no-namespace tag-name fallback.
- `soap/SoapMessageTest` +9 — the namespace-fallback arms of parseRequest
  (no-namespace action → "" service type; unused xmlns:* attribute; no
  SOAP namespace → findSoapBody local-name fallback), the no-action /
  malformed-XML rejections, parseResponse no-response-element rejection,
  fault parsing with/without UPnP detail, and the standalone parseFault
  entry (with fault / no fault / malformed).
  Gotchas: `extractNamespaceFromAttributes` returns `""` (not null) when no
  xmlns attribute matches; a parsed request's values are in `arguments()`
  (a SoapMessage's `outputArguments()` is the response-side map).
- `mediaserver/DidlLiteParserTest` +3 — the public `serializeItem` entry
  (container + item with protocolInfo/size/duration), the res-attribute
  skip arms (invalid protocolInfo/size/duration/resource URL), and the
  no-namespace `getElementsByTagName("item")` fallback.
- `dlna/DlnaHeadersTest` +1 — the DlnaFlags varargs toHexString (incl. the
  empty-set arm), fromHexString round-trip + invalid-input rejections, the
  bitMask accessor, and interactiveFlags.

**Result**: 549 tests (was 529), 0 failures; line coverage 82.61% → 84.22%
(3549/4214) on a single local run. The good-run baseline moved +1.6%, so a
bad-multicast run (worst observed ≈ −1.5%) now lands ≈ 82.7% instead of
81.7% — the E2E variance still exists but no longer approaches the floor.

README Tests badge: 529 → 549.

## 2026-12-19: pending-fetch claim made time-bounded — the in-flight sibling of the failed-device backoff (CI 136301938294)

### Background
CI 136301938294 (ubuntu part c): `MediaServerDeviceSsdpE2ETest` starved the
90 s discovery latch with the rig's diagnostic showing BOTH transport legs
alive — 4 NOTIFY alive, 36 M-SEARCH responses (= 9 rescans × 4 USN, the
legs were alive the whole run), exactly 1 description-fetch attempt, NO
FailedDevice record, the device never registered. Mechanism: one
description fetch hung in `httpClient.send` under a machine stall; the
in-flight marker (`pendingFetches` — a `Set`, added by the guard, removed
only in `fetchAndRegisterDevice`'s finally) was never released; every
subsequent SSDP event for the UDN early-returned at the pending guard
(~35 events over the 90 s window) and the latch starved.

### Root cause (Flake-Fix classification)
Environmental coupling, structurally fixable — the 2026-12-18/19
D-55/135085157416 work made the FAILED state time-bounded
(`FAILED_RETRY_AFTER` backoff) but never the IN-FLIGHT state: a stalled
fetch outlives every event cadence, and a guard cleared only by the
stalled operation's finally parks the key behind a dead claim. The E2E
test itself violated no guideline (D-38 scale, driven recovery, and the
rig-specific diagnostic correctly localized the stage: "legs alive + 1
attempt + no FailedDevice" points exactly at the in-flight guard). The
MISSING guideline: in-flight/pending guard states must be time-bounded
like the negative cache (now a root AGENTS.md Testing rule + upnp
AGENTS.md note).

### Changes
- `controlpoint/ControlPoint` — `pendingFetches` Set → UDN → claim-
  timestamp (epoch ms) `ConcurrentHashMap`; new `claimFetch(udn)` guard
  shared by `handleDeviceDiscovered` and `handleSearchResponse`: refuses
  when cached / inside the failed-fetch backoff / behind a FRESH claim;
  a claim older than `PENDING_STALE_AFTER` (30 s, the D-38 scale — must
  outlast the 5 s `HTTP_TIMEOUT` + stall headroom, stay inside the 90 s
  E2E latch) belongs to a stalled fetch and is RECLAIMED (re-stamped);
  each claim is unique (a reclaim is ≥ the window newer than the stamp
  it replaces) and the fetch's finally removes exactly its own stamp
  (`remove(udn, stamp)`) so a concurrent stale-reclaim in flight survives
  the old fetch's finally. New package-private `pendingStaleAfter()`
  seam mirroring `failedRetryAfter()` (testability only, no behavior
  change).
- `ControlPointFailedRetryTest` +2 pins (no new class — the sibling guard
  lives in the same rig): `freshPendingClaimSuppressesConcurrentEvents`
  (a fresh claim — fetch in flight against a self-started HOLDING
  `HttpServer`, 2 s hold inside the 5 s HTTP_TIMEOUT — suppresses the
  duplicate SearchResponse; after the fetch fails and releases the claim,
  the next event fetches again) and
  `stalePendingClaimIsReclaimedByTheNextEvent` (shrunken 300 ms window +
  guaranteed-elapse 500 ms lower-bound sleep — the duplicate event
  starts a SECOND fetch while the first is still in flight; pre-fix the
  marker suppressed it forever). Mutation-verified: removing the stale
  branch from `claimFetch` fails the reclaim pin.
- The `SearchResponse` path is the deterministic test seam: it claims
  synchronously on the driving thread; `DeviceDiscovered` claims on a
  virtual thread (the marker is not guaranteed held when
  `handleSsdpEvent` returns).

### Verification
- `./gradlew :lego-flow-upnp:test` — full suite green on macOS (L3 E2E
  environment-gated as designed), including `MediaServerDeviceSsdpE2ETest`
  (the class that starved on CI).
- Coverage run (`rm test.exec && ./gradlew :lego-flow-upnp:test --rerun
  :lego-flow-upnp:jacocoTestReport -PenableCoverage=true`): line
  coverage 84.22% → 84.26% (3560/4225) — above the 0.81 floor with the
  new lines covered by the pins.
- README Tests badge: 549 → 551.

---

## 2026-12-20: L3 E2E discovery split at the wire — checkpoint trail + explicit refetch drive (CI 136766760707)

### Background
CI run 136766760707's single failure: part c `:lego-flow-upnp:test`,
`MediaServerDeviceSsdpE2ETest.discoveryBrowseAndContentBytesRoundTrip` —
the 90 s discovery latch starved with BOTH transport legs demonstrably
alive (rig UDN: 4 NOTIFY alive, 36 M-SEARCH responses; LAN-wide: 4 NOTIFY,
46 M-SEARCH arms) and **1** description-fetch attempt, no FailedDevice
record, no registration. This is the THIRD CI failure of this lineage in
a short window (135085157416: parked in the unbounded negative cache →
the 30 s `FAILED_RETRY_AFTER` backoff; 136301938294: parked behind the
unbounded in-flight claim → the 30 s `PENDING_STALE_AFTER` stale
reclaim; this run: a parking state the pre-fix aggregate counts could not
even localize). Two blind spots in the diagnostic, demonstrated in the
log + code: (a) the "GET description" message-log entry carried the
LOCATION only — `expectLatch`'s "1 description fetch attempt(s)" was a
LAN-WIDE count presented as rig-specific (it could not say whether that
one attempt was the rig's); (b) with 40 rig events in the window and one
total fetch attempt, the state is consistent with the background fetch
vthread parked under load (the documented 5–15 s dispatch regime, 3 min
whole-machine stall worst case) — the claim's stale reclaim re-stamps on
the next event, but the RECLAIMED fetch also runs on a fresh vthread that
a stalled carrier never schedules, so no event cadence outwaits a parked
chain. Classification (Flake-Fix Discipline): environmental coupling in
the TEST'S reliance on the background vthread chain — and the trigger
rule fires (same module, >2 flakes in a short window): stop patching
parked-state classes one by one, redesign the test's isolation.

### Changes
- **`ControlPoint` — checkpoint trail (traceability)**: the message log
  (disabled by default; the E2E enables it) now carries the UDN-scoped
  pipeline checkpoints — `Fetch claim` / `Fetch stale-reclaim`
  (`claimFetch`), `GET description: {udn} @ {location}` (was location-only
  — the blind spot), `Description XML for {udn}` (pre-existing),
  `Device registered: {udn}`, `Fetch failed: {udn} — {error}`. The starve
  diagnostic localizes the parked stage: wire dead vs backoff guard vs
  fetch started-not-completed vs classify/notify parked.
- **`ControlPoint.refetchDevice(udn, location)` — the explicit drive
  (control)**: synchronous on the calling thread (the 5 s HTTP_TIMEOUT
  bounds it), refused while the UDN is registered, and re-stamps over a
  HELD in-flight claim — fresh or stale: an explicit action (the UI
  retry for the Unrecognized category; the L3 rescue) outranks a possibly
  stalled background fetch AND the failed-fetch backoff (the per-UDN form
  of `refresh()`'s backoff lift). The stamp protocol (`remove(udn,
  stamp)`) keeps the superseded fetch's finally from removing the new
  claim; a double registration dedupes on the device cache. A LATE
  failure of the superseded fetch must not record a stale FailedDevice
  for an already-registered UDN (the rescue interleaving — guard added
  in `fetchAndRegisterDevice`'s catch).
- **`MediaServerDeviceSsdpE2ETest` — the discovery wait is SPLIT AT THE
  WIRE, and registration is asserted on the REGISTRY, not on a listener
  event**: `awaitWireSeen` — a 90 s latch on the CP's message log for a
  rig SSDP event (the L3's unique claim: real multicast delivers the UDN
  to the CP); `driveRegistration` — drives `refetchDevice` (5 s cadence,
  90 s budget) until the rig registers, idempotent against the background
  fetch, which wins the race and makes the drive a no-op; its
  `discoverMediaServers` membership read IS the registration assertion.
  The original `awaitUdn` listener latch for registration was RACY and
  removed (see Verification — the local load run demonstrated the
  race): the device announces in `startRig`, BEFORE the test method's
  first statement, so the background fetch can complete the whole
  NOTIFY → fetch → register chain while the test worker is descheduled,
  and a one-shot event fired in the past never re-fires for a listener
  added afterwards; the registry read sees a registration regardless of
  when it landed. The `awaitUdn` latch stays for the byebye phase only,
  where the event is forward in time (listener in place before
  `device.stop()` sends the byebye). The per-method backstops outlast
  the ladder SUMS (D-39): class 200 s (wire 90 + drive 90), 300 s where
  a 90 s delivery/byebye latch follows. `expectLatch`'s starve message
  is the checkpoint trail.
- **`ControlPointSsdpE2ETest` — diagnostic upgrade only**: its `expectLatch`
  reads the same UDN-scoped checkpoint trail (it has the same blind spot;
  all three demonstrated failures were in the class above — its rig core
  answers no M-SEARCH). The `refetchDevice` seam is available to a
  follow-up drive redesign if it flakes.
- **`ControlPointFailedRetryTest` — the seam's unit pins** (in the
  existing class): `explicitRefetchRescuesAParkedInFlightFetch` (a
  FRESH in-flight claim — the event path is suppressed — is re-stamped by
  the explicit drive, which registers synchronously; the superseded
  fetch's finally keeps the new claim), `lateFailureOfASupersededFetchDoesNotRecordAfterRegistration`
  (the guard above), `checkpointTrailLandsInMessageLog` (the UDN-scoped
  claim → fetch → registered checkpoints land in order — the blind-spot
  fix).

### Verification
- Mutation arms: the drive call neutralized in `refetchDevice` → BOTH
  rescue pins RED (the checkpoint pin stays green — the drive is not
  needed for the trail); guard removed → the late-failure pin RED.
- `:lego-flow-upnp:test` + `:lego-flow-ftp:test` in `--parallel`
  (same-host concurrent load, the part-c regime) FAILED the first run:
  `deviceStopSendsByebyeAndControlPointForgetsIt` starved the 10 s
  `added` listener latch while the test XML's system-err showed the rig
  WAS registered — by `cp-fetch-0` (the background fetch vthread) — with
  no listener-exception warning. Mechanism (the observer-arrival race):
  under load the test worker descheduled in the gap between `startRig`
  (which runs `device.start()` → initial NOTIFY) and the test method's
  first statement, the fetch vthread completed the whole chain with an
  EMPTY listener list, and the `onDeviceAdded` notification landed in
  the past — a latch added afterwards can never fire. The first test of
  the class (same shape, lighter load at its moment) registered after
  the listener and passed; the fourth (sustained load) did not. Fix:
  registration asserted on the registry (the drive's membership read /
  `discoveredServer()`), the `added` latch removed from both tests, the
  listener kept only for the forward byebye event (the sibling
  `ControlPointSsdpE2ETest` is structurally safe on this axis — its
  latch is added BEFORE `announce()`, so its first wire event is
  forward). After the fix: the full upnp suite 554 tests, 0 failures
  (49 classes, 0 skipped — the L3 suites ran real multicast locally),
  and TWO consecutive `--parallel` upnp+ftp load runs green with no
  failures in the XML.

README Tests badge: 551 → 554.

## 2026-12-25: Docs audit — AGENTS.md run-ID removal

- `AGENTS.md` — removed the four CI run-ID citations (136301938294 ×2, 136766760707 ×2) from the `ControlPoint` invariant bullet and the `ControlPointFailedRetryTest` / `MediaServerDeviceSsdpE2ETest` entries: the invariants (time-bounded failed-device backoff, time-bounded in-flight fetch claim, wire-split discovery wait, UDN-scoped message log) are unchanged, and the case history stays in this doc/REQUIREMENTS.md (the entries now point here).

## 2026-12-29: ContentDirectory container index — a container-typed addContent was never browsable (found by the live upnpclient interop)

- **The defect** — `ContentDirectory.addContent(item)` for a CONTAINER-typed `ContentItem` stored the item but never registered it in the `containers` index (only the root `"0"` went through `addContainer`); `browseDirectChildren` resolves `ObjectID` through that index, so a control point browsing a container-typed item's children got a SILENTLY EMPTY list — no error, no log. Discovered live by the reference control point (upnpclient 2.0.3, the reverse-cell interop): the lego `MediaServerDevice`'s nested containers were invisible to a real CP.
- **Fix** — `addContent` now indexes container-typed items (the same `ContentContainer` record `addContainer` builds); `removeContent` un-indexes them. Both add paths index — the invariant is recorded in doc/ARCHITECTURE.md (ContentDirectory Service).
- **Unit pins (the user directive: this gap "MUST HAVE BEEN DISCOVERED ON unit tests level — surely they must be added")** — `ContentDirectoryTest`: `testAddContentOfContainerTypeIsBrowsableAndLinksChildren` (a container "2" added via `addContent` appears in the root browse with type CONTAINER, and its children resolve through a `browse("2")`), `testRemoveContentUnindexesContainer` (both arms — a container added via `addContent` and one via `addContainer` — become unbrowsable and `getContainer`-null after `removeContent`).
- **Documented deferred deviation (not fixed here)** — Browse on an INVALID ObjectID returns a silent empty instead of spec error 701 "No such object" (ContentDirectory v4-2015 §5.5.8.5 Table 32) — tracked, separate effort.
- Pinned spec (new): `doc/specs/UPnP-av-ConnectionManager-v1-Service.pdf` (v1.0.1, 70 pp) — the `Source`/`Sink` GetProtocolInfo naming evidence (below).

## 2026-12-29: SCPD model generation enforced — spec-pinned `ScpdDocument` models replace the hardcoded XML text blocks

- **Directive** — check whether the hardcoded SCPD should be replaced by a generated one, then enforce the generator/parser and add tests for the generation/parsing path (no invented names/structures — every argument triple and allowed value is spec-verified).
- **Change** — all four services now own `public static final ScpdDocument SCPD` (the existing `ssg.legoflow.upnp.device` model chain: `ActionDescription`/`ArgumentDescription`/`StateVariableDescription` with allowed values) and `generateScpd()` delegates to `SCPD.toXml()` — the hardcoded XML text blocks are gone; the model is the single source of truth, the served XML its serialization (doc/ARCHITECTURE.md, Service Types).
- **Spec pins** — ContentDirectory: Browse's ten argument triples + `A_ARG_TYPE_BrowseFlag` allowed values EXACTLY {BrowseMetadata, BrowseDirectChildren} (v4-2015 §5.3.17/§5.5.8; v2-2006 §2.3.12 — the anacrolix/dms reference SCPD carries the same two values; the live upnpclient sends them through its SCPD-validated path). ConnectionManager: the GetProtocolInfo OUT arguments are NAMED `Source`/`Sink` per v1.0.1 §2.4.1.1 Table 4 (the related state variables carry the SourceProtocolInfo/SinkProtocolInfo names) + the five-action table. AvTransport (13 actions / 26 state variables incl. SeekMode + CurrentPlayMode allowed values), RenderingControl (10 actions / 6 state variables incl. the ui2 0-100 step-1 ranges + Channel allowed values).
- **Tests (+10)** — the round-trip contract `ScpdDocument.parseXml(generateScpd()) == SCPD` per service (generation/parsing contract — sanity, not spec-proof), the spec-table pins above, and handler cross-checks (`handleAction` response-map keys == the model's OUT argument names — the names a control point reads responses by). The independent parser in the evidence chain is the live upnpclient validating the REGENERATED document through its own parse+validate path (the in-VM reverse-cell re-run passed against the generated XML, incl. the BrowseFlag allowedValues).
- Module suite: 556 → 566 tests, 0 failures. README Tests badge: 554 → 566 (the badge had lagged the 554→556 unit pins; this entry realigns it).

## 2026-12-30: Documentation audit (task #27, S1 + #28) — SCPD line precision fix; the iot category parent gained its missing docs

- S1: the §2.3 SCPD line now states the actual generation contract — each
  service's `generateScpd()` returns the spec-pinned `ScpdDocument` model's
  `toXml()`, with the `parseXml(generateScpd()) == model` round trip as the
  generation/parsing contract; the Verification column names the per-service
  `generateScpd()` + the round-trip pins. (No behavior change — the SCPD
  model-generation work predates this entry.)
- #28: the `iot/` category parent had NO docs (non-compliant) — iot/README.md
  + iot/AGENTS.md created (sub-module table + Demo Applications with source
  links + build commands), CLAUDE.md symlinked.

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the upnp README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — UPnP Forum specs recovered + pinned (6 docs) (task #48)

The legacy UPnP Forum spec PDFs were removed from upnp.org (the site now serves an OCF SPA landing page for every path): 6 docs recovered from Internet Archive captures of the genuine upnp.org URLs (UDA 1.0, UDA 1.1, AV Architecture:1, AVTransport:1, RenderingControl:1, ContentDirectory:1) — provenance note in the README; the 4 pre-existing docs stay. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
