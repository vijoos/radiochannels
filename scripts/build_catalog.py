"""Builds catalog.json (channels, colours, episodes) from the Internet Archive and writes catalog_report.md.

Everything is configured in channels.json: each channel has a name, a colour and a list of series.
A series is a plain name, or {"series": "Name", "query": "search words", "also": ["Other spelling"]}.
Add a new channel there and the app picks it up with no app update."""
import json, os, re, time, urllib.error, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

MIN_S, MAX_S, MAX_ITEMS, MAX_EPS = 480, 3900, 100, 300
BREAK_ITEMS = ["Old_Radio_Adverts_01", "RadioCommercialsShows"]
LINK_CHECK = os.environ.get("SKIP_LINK_CHECK") != "1"
UA = {"User-Agent": "RadioChannelsBuilder/2.0 (personal, non-commercial)"}
DATE_RE = re.compile(r"(?<!\d)(\d{4}|\d{2})[-._](\d{2})[-._](\d{2})(?!\d)")
COMPACT_RE = re.compile(r"(?<!\d)(\d{2})(\d{2})(\d{2})(?!\d)")
PARTIAL_RE = re.compile(r"\b(\d{4}|x{2,4})-(\d{2}|xx)-(\d{2}|xx)\b", re.I)
EP_RE = re.compile(r"\(\s*#?(\d{1,4})\s*\)")
EP2_RE = re.compile(r"\b(?:ep|episode)\.?\s*#?(\d{1,4})\b", re.I)
HASH_RE = re.compile(r"\s*-\s*[0-9a-f]{12,}\s*$", re.I)
TRIM = " -\u2013\u2014.,:;_"


def fetch(url):
    err = None
    for i in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r:
                return json.load(r)
        except Exception as e:
            err = e
            time.sleep(2 * (i + 1))
    print("FAILED", url, err)
    return None


def norm(s):
    return re.sub(r"[^a-z0-9]+", " ", str(s).lower()).strip()


def secs(v):
    try:
        v = str(v)
        if ":" in v:
            t = 0.0
            for x in v.split(":"):
                t = t * 60 + float(x)
            return int(t)
        return int(float(v))
    except Exception:
        return 0


def valid_date(y, mo, d):
    y = y + 1900 if y < 100 else y
    if 1920 <= y <= 1975 and 1 <= mo <= 12 and 1 <= d <= 31:
        return "%04d-%02d-%02d" % (y, mo, d)
    return None


def parse_name(raw, series):
    """Returns (air date 'YYYY-MM-DD' / 'YYYY-MM' / 'YYYY' or None, episode number or None, clean title or '')."""
    base = raw.rsplit("/", 1)[-1].replace("_", " ")
    base = HASH_RE.sub("", base).strip()
    if re.fullmatch(r"[0-9a-fA-F]{16,}", base):
        return None, None, ""
    date, src = None, base
    m = DATE_RE.search(base) or COMPACT_RE.search(base)
    if m:
        date = valid_date(*(int(x) for x in m.groups()))
        if date:
            post = base[m.end():]
            src = post if re.search(r"[A-Za-z]", post) else base[:m.start()] + " " + post
    if not date:
        p = PARTIAL_RE.search(base)
        if p:
            if p.group(1).isdigit() and 1920 <= int(p.group(1)) <= 1975:
                date = p.group(1) + ("-" + p.group(2) if p.group(2).isdigit() else "")
            src = base[:p.start()] + " " + base[p.end():]
    t = src
    t = re.sub(r"\b\d+m\d+s\b", " ", t)
    t = re.sub(r"\(\s*\d+\s*-\s*\d+\s*\)", " ", t)
    t = re.sub(r"(?<![\d-])\d{5,}(?![\d-])", " ", t)
    t = re.sub(r"\bAFRT?S\b", " ", t)
    t = PARTIAL_RE.sub(" ", t)
    t = re.sub(r"\s+", " ", t).strip(TRIM)
    words = [re.escape(w) for w in re.findall(r"[A-Za-z0-9']+", series)]
    if words:
        s = re.search(r"[\s_\-]*".join(words), t, re.I)
        if s:
            t = t[s.end():].strip(TRIM)
        else:
            ini = "".join(w[0] for w in re.findall(r"[A-Za-z0-9]+", series)).upper()
            pre = re.match(r"^(%s|%s)\b" % (re.escape(ini), "".join(words)), t, re.I) if len(ini) >= 3 else None
            if pre:
                t = t[pre.end():].strip(TRIM)
    ep = None
    if date:
        n = re.match(r"^0*(\d{1,4})[\s\-]+(?=\S)", t)
        if n:
            ep = int(n.group(1))
            t = t[n.end():]
    if ep is None:
        e = EP_RE.search(t) or EP2_RE.search(t)
        if e:
            ep = int(e.group(1))
            t = t[:e.start()] + " " + t[e.end():]
    t = re.sub(r"\s+", " ", t).strip(TRIM)
    t = re.sub(r"(\s\d{1,3}){2,}$", "", t).strip(TRIM)
    return date, ep, (t if re.search(r"[A-Za-z]", t) else "")


def junk(t):
    return len(t) > 70 or re.fullmatch(r"[0-9a-fA-F]{12,}", t) is not None


def entry(e):
    if isinstance(e, str):
        return e, [e], [e]
    names = [e["series"]] + list(e.get("also", []))
    return e["series"], [e.get("query", e["series"])] + list(e.get("also", [])), names


def find(queries, names):
    docs, seen = [], set()
    for q in queries:
        qs = urllib.parse.urlencode([("q", 'collection:oldtimeradio AND title:("%s")' % q), ("fl[]", "identifier"),
                                     ("fl[]", "title"), ("rows", 150), ("output", "json")])
        d = fetch("https://archive.org/advancedsearch.php?" + qs)
        for x in ((d or {}).get("response") or {}).get("docs", []):
            if x.get("identifier") not in seen:
                seen.add(x.get("identifier"))
                docs.append(x)
    keys = [re.sub(r"^the ", "", norm(n)) for n in names]
    hits = [x for x in docs if any(k in norm(str(x.get("identifier", "")) + " " + str(x.get("title", ""))) for k in keys)]
    return hits[:MAX_ITEMS], len(docs)


def episodes(ident):
    md = fetch("https://archive.org/metadata/" + ident) or {}
    has_desc = bool(str((md.get("metadata") or {}).get("description", "")).strip())
    out, skipped = {}, 0
    for f in md.get("files", []):
        n = f.get("name", "")
        if not n.lower().endswith(".mp3"):
            continue
        d = secs(f.get("length"))
        if not MIN_S <= d <= MAX_S:
            skipped += 1
            continue
        stem = n.rsplit(".", 1)[0]
        if stem in out and f.get("source") != "original":
            continue
        out[stem] = {"stem": stem, "tag": str(f.get("title") or "").strip(),
                     "u": "https://archive.org/download/%s/%s" % (ident, urllib.parse.quote(n)), "d": d}
    return list(out.values()), skipped, has_desc


def fetch_items(hits):
    """Fetches item metadata in small parallel chunks; the caller can stop early."""
    for i in range(0, len(hits), 12):
        with ThreadPoolExecutor(6) as ex:
            for res in ex.map(lambda h: episodes(h["identifier"]), hits[i:i + 12]):
                yield res


def alive(url):
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=UA, method="HEAD"), timeout=20):
            return True
    except urllib.error.HTTPError as e:
        return e.code not in (403, 404, 410)
    except Exception:
        return True


def check_links(catalog):
    """Removes episodes whose file answers 403/404/410. Network errors keep the episode."""
    removed = {}
    items = [(ch, i) for ch, lst in catalog.items() for i in range(len(lst))]
    with ThreadPoolExecutor(12) as ex:
        res = list(ex.map(lambda ci: alive(catalog[ci[0]][ci[1]]["u"]), items))
    dead = {items[i] for i, ok in enumerate(res) if not ok}
    for ch in catalog:
        keep = []
        for i, e in enumerate(catalog[ch]):
            if (ch, i) in dead:
                removed[e["s"]] = removed.get(e["s"], 0) + 1
            else:
                keep.append(e)
        catalog[ch] = keep
    return removed


def station_breaks():
    """Short old commercials / station breaks (10 s to 5 min) for the optional 'between episodes' setting."""
    out, seen = [], set()
    for ident in BREAK_ITEMS:
        md = fetch("https://archive.org/metadata/" + ident) or {}
        for f in md.get("files", []):
            n = f.get("name", "")
            d = secs(f.get("length"))
            stem = n.rsplit(".", 1)[0]
            if n.lower().endswith(".mp3") and 10 <= d <= 300 and stem not in seen and len(out) < 150:
                seen.add(stem)
                title = (f.get("title") or stem.rsplit("/", 1)[-1]).replace("_", " ").strip()[:60]
                out.append({"s": "Station break", "t": title, "u": "https://archive.org/download/%s/%s" % (ident, urllib.parse.quote(n)), "d": d})
    return out


def candidates(configured):
    qs = urllib.parse.urlencode([("q", "collection:oldtimeradio"), ("fl[]", "identifier"), ("fl[]", "title"),
                                 ("fl[]", "downloads"), ("sort[]", "downloads desc"), ("rows", 100), ("output", "json")])
    d = fetch("https://archive.org/advancedsearch.php?" + qs)
    docs = ((d or {}).get("response") or {}).get("docs", [])
    keys = [re.sub(r"^the ", "", norm(s)) for s in configured]
    out = []
    for x in docs:
        text = norm(str(x.get("identifier", "")) + " " + str(x.get("title", "")))
        if not any(k in text for k in keys):
            out.append("%s (%s downloads)" % (x.get("identifier", "?"), x.get("downloads", "?")))
    return out[:40]


def pct(a, b):
    return "%d%%" % round(100.0 * a / b) if b else "-"


def main():
    with open("channels.json") as f:
        cfg = json.load(f)
    catalog, samples, shown, configured = {}, {}, {}, []
    tot = {"eps": 0, "date": 0, "ep": 0, "title": 0, "tag": 0}
    lines = []
    for ch, spec in cfg.items():
        catalog[ch] = []
        lines += ["## " + spec["name"], "", "| Series | Items | Episodes | Air date | Ep. no. | Clean title | Tag title | Item description |",
                  "|---|---|---|---|---|---|---|---|"]
        for e in spec["series"]:
            series, queries, names = entry(e)
            configured += names
            hits, raw = find(queries, names)
            seen, eps, short, descs = set(), [], 0, 0
            c = {"date": 0, "ep": 0, "title": 0, "tag": 0}
            miss = []
            for lst, sk, hd in fetch_items(hits):
                short += sk
                descs += 1 if hd else 0
                for r in lst:
                    d1, e1, t1 = parse_name(r["stem"], series)
                    d2, e2, t2 = parse_name(r["tag"], series) if r["tag"] else (None, None, "")
                    date = d1 or d2
                    ep = e1 if e1 is not None else e2
                    title = t1 if t1 and not junk(t1) else (t2 if t2 and not junk(t2) else "")
                    final = title or "Untitled episode"
                    k = ((date or "") + norm(final)) if title else r["stem"]
                    if k in seen or len(eps) >= MAX_EPS:
                        continue
                    seen.add(k)
                    item = {"s": series, "t": final, "u": r["u"], "d": r["d"]}
                    if date:
                        item["a"] = date
                        c["date"] += 1
                    elif len(miss) < 3:
                        miss.append(r["stem"].rsplit("/", 1)[-1])
                    if ep is not None:
                        item["n"] = ep
                        c["ep"] += 1
                    c["title"] += 1 if title else 0
                    c["tag"] += 1 if r["tag"] else 0
                    eps.append(item)
                if len(eps) >= MAX_EPS:
                    break
            catalog[ch] += eps
            n = len(eps)
            tot["eps"] += n
            for k in c:
                tot[k] += c[k]
            flag = " **CHECK: none found**" if not eps else (" (few)" if n < 15 else "")
            lines.append("| %s%s | %d of %d | %d | %s | %s | %s | %s | %d of %d items |" % (
                series, flag, len(hits), raw, n, pct(c["date"], n), pct(c["ep"], n),
                pct(c["title"], n), pct(c["tag"], n), descs, len(hits)))
            if miss:
                samples[series] = miss
            shown[series] = ["%s | %s | %s" % (x["t"], x.get("a", "no date"), x.get("n", "no no.")) for x in eps[:3]]
            time.sleep(0.3)
        lines += ["", "Channel total: %d episodes" % len(catalog[ch]), ""]
    dead = check_links(catalog) if LINK_CHECK else {}
    breaks = station_breaks()
    total = sum(len(v) for v in catalog.values())
    head = ["# Catalog report", "",
            "Overall: %d episodes after link check (%d dead links removed). Air date parsed for %s, episode number for %s, "
            "real title for %s, embedded tag title for %s." % (total, sum(dead.values()), pct(tot["date"], tot["eps"]),
                                                              pct(tot["ep"], tot["eps"]), pct(tot["title"], tot["eps"]),
                                                              pct(tot["tag"], tot["eps"])),
            "", "Series marked CHECK need a different search query in channels.json.", ""]
    tail = ["## Dead links removed", ""] + (["- %s: %d" % kv for kv in dead.items()] or ["- none"])
    tail += ["", "## Sample parsed results (title | air date | episode no.)", ""]
    tail += ["- %s: %s" % (s, " ;; ".join(v)) for s, v in shown.items()]
    tail += ["", "## Station breaks", "", "- %d short clips found (needs at least a few for the setting to do anything)" % len(breaks)]
    tail += ["", "## Filenames where no air date could be read (up to 3 per series)", ""]
    tail += ["- %s: %s" % (s, "; ".join(m)) for s, m in samples.items()]
    tail += ["", "## Popular items in the collection not on any channel yet", ""]
    tail += ["- " + x for x in candidates(configured)]
    out = {"built": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
           "meta": [{"key": k, "name": v["name"], "color": v["color"], "icon": v.get("icon", "radio")} for k, v in cfg.items()],
           "breaks": breaks, "channels": catalog}
    os.makedirs("app/src/main/assets", exist_ok=True)
    for p in ("app/src/main/assets/catalog.json", "catalog.json"):
        with open(p, "w") as f:
            json.dump(out, f)
    with open("catalog_report.md", "w") as f:
        f.write("\n".join(head + lines + tail))
    print("\n".join(head + lines + tail))


if __name__ == "__main__":
    main()
