"""Optional local enrichment for the existing Yingliu Amane / Emby adapter."""

import argparse
import datetime
import fcntl
import hashlib
import os
import re
import subprocess
import sys
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import urlsplit

HOME = Path.home() / ".local/share/yingliu-amane"
sys.path.insert(0, str(HOME))
from sync import E, LIB, PRIVATE, Emby, api, get_detail, library, media, write
from verify import check_film, clean, matches, local_image


def still_url(number, url):
    if not isinstance(url, str):
        return False
    parsed = urlsplit(url)
    if parsed.scheme != "https" or parsed.query or parsed.fragment:
        return False
    if parsed.netloc not in ("pics.dmm.co.jp", "awsimgsrc.dmm.co.jp"):
        return False
    match = re.fullmatch(r"/(?:pics_dig/)?digital/video/([a-z0-9]+)/\1jp-\d{1,3}\.jpg", parsed.path)
    return bool(match and matches(number, match[1]))


def still(url):
    try:
        data = local_image(url) or api("resources/proxy", url=url)
        if (
            not isinstance(data, bytes)
            or not data.startswith(b"\xff\xd8\xff")
            or not 2000 < len(data) < 6 * 1024**2
        ):
            return
        cmd = [
            "/opt/homebrew/bin/magick",
            "-limit",
            "memory",
            "96MiB",
            "-limit",
            "map",
            "128MiB",
            "-limit",
            "disk",
            "0",
            "jpeg:-",
        ]

        def run(*args):
            return subprocess.run(
                cmd + list(args), input=data, capture_output=True, timeout=12, check=True
            ).stdout

        w, h = map(int, run("-format", "%w %h", "info:").split())
        if w * h <= 22000000 and max(w, h) >= 640 and min(w, h) >= 320 and 0.45 < w / h < 2.6:
            return run(
                "-auto-orient", "-strip", "-resize", "2560x2560>", "-quality", "94", "jpeg:-"
            )
    except (OSError, ValueError, subprocess.SubprocessError):
        return


def verified(c):
    byname = {
        Path(i["Path"]).name: i for i in library(c) if i.get("Path", "").startswith("/library/")
    }
    for row in media():
        path = Path(row["path"])
        video = path.name
        if not row["metadata_id"] or video not in byname or path.parent != Path("/cloud/Avdb"):
            continue
        key = hashlib.sha256(video.encode()).hexdigest()[:24]
        target = LIB / key
        item = byname[video]
        if (
            target.is_symlink()
            or not (target / video).is_symlink()
            or os.readlink(target / video) != str(path)
            or item["Path"] != "/library/" + key + "/" + video
            or not row["size"] == item.get("Size")
            or row["size"] <= 0
        ):
            continue
        info = api("metadata/" + str(row["metadata_id"]))
        meta = info["metadata"]
        number = meta["number"]
        if not any(f["path"] == str(path) and f["size"] == row["size"] for f in info["files"]):
            continue
        full = get_detail(c, item["Id"])
        if (
            full.get("LockData")
            or full.get("LockedFields")
            or full.get("Path") != item["Path"]
            or "编号 · " + number not in [t["Name"] for t in full.get("TagItems", [])]
            or not re.search(r"(?<![A-Z0-9])" + re.escape(number) + r"(?![0-9])", video, re.I)
        ):
            continue
        try:
            check_film(number, meta, round(full.get("RunTimeTicks", 0) / 600000000))
        except ValueError:
            continue
        yield target, full, info


def images(target, info, cache, apply, counts):
    meta = info["metadata"]
    urls = list(
        dict.fromkeys(
            u for u in meta["raw"]["dmm"].get("extrafanart", []) if still_url(meta["number"], u)
        )
    )[:40]
    counts["candidates"] += len(urls)
    if not cache:
        return
    folder = PRIVATE / "stills" / target.name
    folder.mkdir(parents=True, exist_ok=True)

    def download(url):
        dest = folder / (hashlib.sha256(url.encode()).hexdigest() + ".jpg")
        if not dest.exists():
            img = still(url)
            if not img:
                return
            tmp = dest.with_suffix(".part")
            tmp.write_bytes(img)
            tmp.replace(dest)
        return dest

    files = [f for f in target.glob("backdrop*.jpg") if f.is_file() and not f.is_symlink()]
    seen = {hashlib.sha256(f.read_bytes()).digest() for f in files}
    with ThreadPoolExecutor(max_workers=3) as workers:
        for result in workers.map(download, urls):
            if not result:
                counts["failed"] += 1
                continue
            counts["ready"] += 1
            data = result.read_bytes()
            digest = hashlib.sha256(data).digest()
            if not apply or digest in seen:
                continue
            for index in range(1, 65):
                dest = target / f"backdrop{index}.jpg"
                if dest.is_symlink() or dest.exists():
                    continue
                with dest.open("xb") as out:
                    out.write(data)
                seen.add(digest)
                counts["added"] += 1
                break


def profile(person, actor):
    name = person["Name"]
    raw = actor.get("raw", {}).get("avbase") or {}
    if (
        actor.get("name") != name
        or not clean(name, 80)
        or not raw.get("name")
        or name not in [raw["name"], *(raw.get("aliases") or [])]
        or person.get("Type") != "Person"
        or person.get("LockData")
        or person.get("LockedFields")
    ):
        return {}
    result = {}
    if raw.get("birthday") and not person.get("PremiereDate"):
        try:
            date = datetime.date.fromisoformat(raw["birthday"])
            if 1850 <= date.year and date <= datetime.date.today():
                result["PremiereDate"] = date.isoformat() + "T00:00:00.000Z"
        except (ValueError, TypeError):
            pass
    location = clean(raw.get("birthplace"), 100)
    if location and not person.get("ProductionLocations"):
        result["ProductionLocations"] = [location]
    if not person.get("Overview"):
        lines = []
        aliases = list(
            dict.fromkeys(
                a
                for a in (clean(x, 80) for x in [raw["name"], *(raw.get("aliases") or [])])
                if a and a != name
            )
        )[:12]
        if aliases:
            lines.append("别名：" + "、".join(aliases))
        height = raw.get("height")
        if isinstance(height, int) and 100 <= height <= 250:
            lines.append(f"身高：{height} cm")
        bio = clean(raw.get("overview"), 1500)
        if bio:
            lines.append(bio)
        if lines:
            result["Overview"] = "\n".join(lines)
    return result


def actors(c, records, counts, apply):
    refs = {}
    for _, item, info in records:
        for p in item.get("People", []):
            actor_id = info.get("actor_ids", {}).get(p["Name"])
            if p["Type"] == "Actor" and str(actor_id).isdigit():
                refs.setdefault(p["Id"], set()).add((p["Name"], actor_id))
    for pid, options in refs.items():
        if len(options) != 1:
            continue
        name, aid = next(iter(options))
        person = get_detail(c, pid)
        if person["Name"] != name or str(person["Id"]) != pid:
            continue
        changes = profile(person, api("actors/" + str(aid)))
        counts["matched"] += 1
        if not changes:
            continue
        counts["changes"] += 1
        if apply:
            backup = PRIVATE / "people-backup"
            backup.mkdir(exist_ok=True)
            path = backup / (pid + ".json")
            if not path.exists():
                write(path, person)
            c.call("Items/" + pid, {**person, **changes})
            fresh = get_detail(c, pid)
            if (
                fresh.get("Name") != name
                or fresh.get("ImageTags") != person.get("ImageTags")
                or any(
                    str(fresh.get(k, ""))[:10] != str(v)[:10]
                    if k == "PremiereDate"
                    else fresh.get(k) != v
                    for k, v in changes.items()
                )
            ):
                raise ValueError("Person update could not be verified")
            counts["updated"] += 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", action="store_true", help="Prepare stills locally")
    parser.add_argument(
        "--apply", action="store_true", help="Add stills and fill missing actor data"
    )
    args = parser.parse_args()
    counts = Counter()
    with (E / "private/refresh.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        c = Emby().login()
        try:
            records = list(verified(c))
            counts["verified"] = len(records)
            actors(c, records, counts, args.apply)
            for target, _, info in records:
                images(target, info, args.cache or args.apply, args.apply, counts)
            if counts["added"]:
                c.call("Library/Refresh", {})
        finally:
            c.logout()
    print(dict(counts))


if __name__ == "__main__":
    main()
