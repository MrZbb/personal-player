"""Offline regression checks against the installed local adapter. Uses synthetic records only."""

import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import details
from amane_overlay import enrich

PERSON = {"Type": "Person", "Name": "林溪"}
ACTOR = {
    "name": "林溪",
    "raw": {
        "avbase": {
            "name": "林小溪",
            "aliases": ["林溪", "林小溪", "林小溪"],
            "birthday": "1990-01-02",
            "birthplace": "山城",
            "height": 170,
            "overview": "纪录片演员",
        }
    },
}


class Details(unittest.TestCase):
    def test_file_and_host_match(self):
        url = "https://pics.dmm.co.jp/digital/video/1test00007/1test00007jp-2.jpg"
        self.assertTrue(details.still_url("TEST-007", url))
        for other in [
            url.replace("https:", "http:"),
            url.replace("pics.dmm.co.jp", "example.org"),
            url.replace("test00007jp", "test00008jp"),
            url + "?x=1",
            url.replace("test00007", "test00008"),
        ]:
            self.assertFalse(details.still_url("TEST-007", other))

    def test_cache_and_rerun_do_not_replace_manual_images(self):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.object(details, "PRIVATE", Path(temp)),
            patch.object(details, "still", return_value=b"example") as load,
        ):
            target = Path(temp) / "movie"
            target.mkdir()
            original = target / "backdrop1.jpg"
            original.write_bytes(b"original")
            url = "https://pics.dmm.co.jp/digital/video/test007/test007jp-1.jpg"
            info = {"metadata": {"number": "TEST-007", "raw": {"dmm": {"extrafanart": [url, url]}}}}
            counts = Counter()
            details.images(target, info, True, False, counts)
            self.assertEqual(list(target.iterdir()), [original])
            for _ in range(2):
                details.images(target, info, True, True, counts)
            self.assertEqual(counts["added"], 1)
            self.assertEqual(load.call_count, 1)
            self.assertEqual(original.read_bytes(), b"original")

    def test_aliases_and_preservation(self):
        fields = details.profile(PERSON, ACTOR)
        self.assertEqual(fields["ProductionLocations"], ["山城"])
        self.assertEqual(fields["PremiereDate"][:10], "1990-01-02")
        self.assertEqual(fields["Overview"], "别名：林小溪\n身高：170 cm\n纪录片演员")
        self.assertEqual(details.profile({**PERSON, **fields}, ACTOR), {})
        self.assertEqual(details.profile({**PERSON, "LockData": True}, ACTOR), {})
        self.assertEqual(details.profile({**PERSON, "Name": "他人"}, ACTOR), {})
        self.assertEqual(details.profile({**PERSON, "Type": "Movie"}, ACTOR), {})

    def test_score_tags_have_one_primary_and_one_entry_per_site(self):
        raw = "<movie><tag>编号 · TEST-007</tag><rating>8.4</rating><tag>评分 · JavDB</tag></movie>".encode()
        extra = {
            "number": "TEST-007",
            "scores": [
                {"source": "DMM", "value": "4.5"},
                {"source": "DMM", "value": "4.7"},
                {"source": "JavDB", "value": "4.9"},
            ],
        }
        result = enrich(raw, extra)
        movie = ET.fromstring(result)
        self.assertEqual(movie.findtext("rating"), "8.4")
        self.assertEqual(
            [t.text for t in movie.findall("tag")],
            ["编号 · TEST-007", "评分 · JavDB", "评分 · DMM · 4.5/5"],
        )
        self.assertEqual(enrich(result, extra), result)
        for bad in ("NaN", "5.01", "0", "-3", "99/100"):
            self.assertNotIn(
                b"DMM", enrich(raw, {**extra, "scores": [{"source": "DMM", "value": bad}]})
            )


if __name__ == "__main__":
    unittest.main()
