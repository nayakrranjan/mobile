#!/usr/bin/env python3
"""Unit tests for MediaSession parsing and expanded Now Playing UI detection."""

from __future__ import annotations

import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import widget_emulator_validate as v


SAMPLE_DUMP_TEMPLATE = """MEDIA SESSION SERVICE (dumpsys media_session)

1 sessions listeners.
Global priority session is com.android.systemui/global (userId=0)
  Metadata: null
  PlaybackState: null
Sessions Stack - have 2 sessions:
  com.android.bluetooth/A2dpSession (userId=0)
    ownerPid=2100, ownerUid=1002, userId=0
    package=com.android.bluetooth
    launchIntent=null
    active=false
    flags=3
    rating type=0
    controllers: 1
    state=PlaybackState {state=PAUSED(2), position=12345, buffered position=0, speed=0.0, updated=100, actions=0, custom actions=[], active item id=-1, error=null}
    audioAttrs=AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x800 tags= bundle=null
    volumeType=1, controlType=2, max=0, current=0, rating=0
    metadata: size=2, description=Unrelated Bluetooth Track, Other Artist, null
  st.monochrome.app/st.monochrome.app.playback.PlaybackService (userId=0)
    ownerPid=5412, ownerUid=10185, userId=0
    package=st.monochrome.app
    launchIntent=null
    active=true
    flags=3
    rating type=0
    controllers: 2
    state=PlaybackState {state=__STATE__, position=__POS__, buffered position=0, speed=__SPEED__, updated=200, actions=3671, custom actions=[], active item id=-1, error=null}
    audioAttrs=AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x800 tags= bundle=null
    volumeType=1, controlType=2, max=0, current=0, rating=0
    metadata: size=4, description=__DESC__
"""


def build_dump(state: str, pos: int, speed: float = 1.0, desc: str = "Dawn Chorus, Monochrome Synth, Emulator Fixtures") -> str:
    return (
        SAMPLE_DUMP_TEMPLATE
        .replace("__STATE__", state)
        .replace("__POS__", str(pos))
        .replace("__SPEED__", str(speed))
        .replace("__DESC__", desc)
    )


class WidgetEmulatorValidateTest(unittest.TestCase):
    def test_parses_monochrome_states_ignoring_unrelated_bluetooth_session(self) -> None:
        cases = [
            ("PLAYING(3)", 3033, 1.0, "PLAYING", 3),
            ("PAUSED(2)", 4120, 0.0, "PAUSED", 2),
            ("BUFFERING(6)", 0, 0.0, "BUFFERING", 6),
            ("STOPPED(1)", 0, 0.0, "STOPPED", 1),
        ]
        for raw_state, pos, speed, expected_name, expected_code in cases:
            dump = build_dump(raw_state, pos, speed)
            parsed = v.parse_monochrome_media_session(dump)
            self.assertTrue(parsed["found"])
            self.assertEqual(raw_state, parsed["state"])
            self.assertEqual(expected_name, parsed["state_name"])
            self.assertEqual(expected_code, parsed["state_code"])
            self.assertEqual(pos, parsed["position_ms"])
            self.assertEqual(speed, parsed["speed"])
            self.assertTrue(parsed["active"])
            self.assertIn("Dawn Chorus", str(parsed["metadata_desc"]))
            st_pair = v.parse_monochrome_media_state(dump)
            self.assertEqual((raw_state, pos), st_pair)

    def test_returns_none_when_only_bluetooth_session_exists(self) -> None:
        bt_only = SAMPLE_DUMP_TEMPLATE.split("  st.monochrome.app/")[0]
        parsed = v.parse_monochrome_media_session(bt_only)
        self.assertFalse(parsed["found"])
        self.assertIsNone(parsed["state"])
        self.assertIsNone(parsed["position_ms"])

    def test_detects_expanded_now_playing_vs_collapsed_home(self) -> None:
        expanded_xml = ET.fromstring(
            """
            <hierarchy>
              <node text="" content-desc="Close" bounds="[24,48][120,144]" />
              <node text="PLAYING FROM" content-desc="" bounds="[140,48][500,100]" />
              <node text="Dawn Chorus" content-desc="" bounds="[64,900][600,980]" />
              <node text="Downloaded" content-desc="" bounds="[64,990][300,1030]" />
              <node text="" content-desc="Shuffle" bounds="[100,1300][200,1400]" />
              <node text="" content-desc="Repeat" bounds="[700,1300][800,1400]" />
              <node text="" content-desc="Lyrics" bounds="[200,1500][300,1600]" />
              <node text="" content-desc="Queue" bounds="[700,1500][800,1600]" />
            </hierarchy>
            """
        )
        self.assertTrue(v.is_expanded_player(expanded_xml))
        self.assertTrue(v.is_expanded_player(expanded_xml, "Dawn Chorus"))
        self.assertFalse(v.is_expanded_player(expanded_xml, "Solar Flare"))

        collapsed_mini_player = ET.fromstring(
            """
            <hierarchy>
              <node text="Dawn Chorus" content-desc="" bounds="[160,1800][600,1850]" />
              <node text="Home" content-desc="" bounds="[100,1950][300,2050]" />
              <node text="Search" content-desc="" bounds="[400,1950][600,2050]" />
              <node text="Library" content-desc="" bounds="[700,1950][900,2050]" />
            </hierarchy>
            """
        )
        self.assertFalse(v.is_expanded_player(collapsed_mini_player))
        self.assertFalse(v.is_expanded_player(collapsed_mini_player, "Dawn Chorus"))


if __name__ == "__main__":
    unittest.main()
