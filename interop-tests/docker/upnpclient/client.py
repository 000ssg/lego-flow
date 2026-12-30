"""UPnP reference CONTROL POINT for the `interop-upnp` group (REVERSE cell)
— the one-shot python upnpclient (pinned 2.0.3) against the in-process
lego MediaServerDevice.

Discovers the device over SSDP (the library's own M-SEARCH — the response
is a UNICAST 200 OK to this container's ephemeral port, which works
because `network_mode: host` shares the lego JVM's network namespace),
loads the description through the library's parser, invokes the
ContentDirectory Browse action (the SCPD-VALIDATED call path: the flag
value is checked against the lego device's own SCPD allowedValues),
fetches a content item over HTTP, and checks ConnectionManager
GetProtocolInfo. Every pin is asserted; the verdict file lands on the
shared /results volume — the host-side test polls THAT FILE (pure
filesystem, no docker CLI needed).

Wire pins (live-verified + spec/reference evidence, WIP.md §8.40):
- BrowseFlag = "BrowseDirectChildren": the ContentDirectory:1 spec value
  (UPnP-av-ContentDirectory v2-2006 §2.3.12, v4-2015 §5.3.17, pinned in
  iot/upnp/doc/specs) and the anacrolix/dms reference SCPD value —
  upnpclient validates it against the lego device's own SCPD, so a
  mismatch faults here, not in the test.
- The marker file (HOSTNAME=...) is written at start and REWRITTEN on
  every discovery retry: the host-side test deletes it in @BeforeAll and
  waits for the rewrite, proving the client is ALIVE in this run (a stale
  verdict from a previous run cannot launder the test).

Exit 0 only if every scenario passed.
"""
import argparse
import re
import socket
import sys
import time

import requests
import upnpclient

MEDIA_SERVER_TYPE = "urn:schemas-upnp-org:device:MediaServer:1"
AUDIO_SIZE = 128 * 1024


def write_marker(path, hostname, waiting=True):
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"HOSTNAME={hostname}\n")
        if waiting:
            f.write("WAITING device discovery\n")
        f.flush()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--friendly", required=True)
    parser.add_argument("--results", required=True)
    parser.add_argument("--deadline", type=int, default=180)
    args = parser.parse_args()

    hostname = socket.gethostname()
    write_marker(args.results, hostname)

    try:
        device = discover(args.friendly, args.deadline, args.results, hostname)
        print(f"DISCOVERED udn={device.udn} location={device.location}", flush=True)
        assert device.device_type == MEDIA_SERVER_TYPE, device.device_type
        assert device.friendly_name == args.friendly, device.friendly_name

        browse = device.find_action("Browse")
        assert browse is not None, "no Browse action on the discovered device"

        # Root container: the one interop container.
        root = browse(ObjectID="0", BrowseFlag="BrowseDirectChildren",
                      Filter="*", StartingIndex=0, RequestedCount=0,
                      SortCriteria="")
        assert int(root["NumberReturned"]) == 1, root
        root_ids = re.findall(r'<(?:item|container) id="([^"]*)"', root["Result"])
        root_titles = re.findall(r"<dc:title>([^<]*)</dc:title>", root["Result"])
        assert root_ids == ["100"], root_ids
        assert root_titles == ["LegoFlow Interop Container"], root_titles

        # The container: the two interop items, ids + titles + res URLs.
        children = browse(ObjectID="100", BrowseFlag="BrowseDirectChildren",
                          Filter="*", StartingIndex=0, RequestedCount=0,
                          SortCriteria="")
        assert int(children["NumberReturned"]) == 2, children
        item_ids = re.findall(r'<item id="([^"]*)"', children["Result"])
        item_titles = re.findall(r"<dc:title>([^<]*)</dc:title>", children["Result"])
        assert sorted(item_ids) == ["200", "201"], item_ids
        assert sorted(item_titles) == ["LegoFlow Interop Audio",
                                       "LegoFlow Interop Video"], item_titles

        # Content delivery: the audio item's res URL serves its bytes.
        res_urls = re.findall(r'<res [^>]*>([^<]+)</res>', children["Result"])
        assert len(res_urls) == 2, res_urls
        audio_url = res_urls[item_titles.index("LegoFlow Interop Audio")]
        body = requests.get(audio_url, timeout=10).content
        assert len(body) == AUDIO_SIZE, f"audio bytes={len(body)}"
        assert body[0] == 0xAB, f"audio first byte={body[0]:#x}"

        # ConnectionManager: the source protocol info is served. The
        # GetProtocolInfo OUT arguments are NAMED "Source"/"Sink" by the
        # spec (ConnectionManager v1.0.1 §2.4.1.1, Table 4 — the related
        # state variables are SourceProtocolInfo/SinkProtocolInfo);
        # upnpclient keys its result dict by the SCPD argument name.
        gi = device.find_action("GetProtocolInfo")
        assert gi is not None, "no GetProtocolInfo action"
        proto = gi()
        assert "http-get" in str(proto.get("Source")), proto

        with open(args.results, "w", encoding="utf-8") as f:
            f.write("OK\n")
            f.write(f"UDN={device.udn}\n")
            f.write(f"LOCATION={device.location}\n")
            f.write(f"ROOT_ITEMS={root['NumberReturned']}\n")
            f.write(f"CONTAINER_ITEMS={children['NumberReturned']}\n")
            f.write(f"TITLES={' ; '.join(item_titles)}\n")
            f.write(f"MEDIA_BYTES={len(body)}\n")
            f.write(f"PROTOCOL_INFO={str(proto.get('Source'))[:80]}\n")
        print("VERDICT OK", flush=True)
        return 0
    except Exception as exc:  # noqa: BLE001 — the verdict must always be written
        import traceback
        with open(args.results, "w", encoding="utf-8") as f:
            f.write(f"FAIL {exc}\n")
            f.write("".join(traceback.format_exception(exc))[-2000:] + "\n")
        print(f"VERDICT FAIL: {exc}", flush=True)
        return 1


def discover(friendly, deadline, marker_path=None, hostname=None):
    # The marker is REWRITTEN on every discovery retry (the host-side test
    # deletes the file in @BeforeAll and waits for the rewrite as proof the
    # client is alive in THIS run — a stale verdict from a previous run
    # must not launder the test).
    end = time.monotonic() + deadline
    while time.monotonic() < end:
        if marker_path is not None:
            write_marker(marker_path, hostname)
        try:
            devices = upnpclient.discover(timeout=5)
        except Exception as exc:  # noqa: BLE001 — retry the scan
            print(f"scan error: {exc}", flush=True)
            time.sleep(2)
            continue
        for d in devices:
            if (d.device_type == MEDIA_SERVER_TYPE
                    and d.friendly_name == friendly):
                return d
        time.sleep(2)
    raise RuntimeError(
        f"no MediaServer with friendlyName={friendly!r} within {deadline} s "
        f"(scanned {int(deadline / 7)} times)")


if __name__ == "__main__":
    sys.exit(main())
