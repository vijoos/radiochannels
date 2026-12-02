"""Builds app/src/main/assets/catalog.json from the Internet Archive and writes catalog_report.md.

Series lists live in channels.json at the repo root. Each entry is either a plain series name,
or {"series": "Name", "query": "different search words"} when the plain name finds poor results.
Only the seven existing channel names work in the app for now; add series freely inside them."""
import json, re, time, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor

MIN_S, MAX_S, MAX_ITEMS, MAX_EPS = 480, 3900, 100, 300
UA = {"User-Agent": "RadioChannelsBuilder/1.1 (personal, non-commercial)"}
DATE_RE = re.compile(r"(?<!\d)(\d{4}|\d{2})[-._](\d{2})[-._](\d{2})(?!\d)")
EP_RE = re.compile(r"\(\s*#?(\d{1,4})\s*\)")
EP2_RE = re.compile(r"\b(?:ep|episode)\.?\s*#?(\d{1,4})\b", re.I)
TRIM = " -\u2013\u2014.,:;"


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


def parse_name(stem, series):
    """Returns (air_date or None, episode_no or None, clean_title or '')."""
    base = stem.rsplit("/", 1)[-1].replace("_", " ")
    date = ep = None
    m = DATE_RE.search(base)
    if m:
        y, mo, d = (int(x) for x in m.groups())
        y = y + 1900 if y < 100 else y
        if 1920 <= y <= 1975 and 1 <= mo <= 12 and 1 <= d <= 31:
            date = "%04d-%02d-%02d" % (y, mo, d)
            base = base[:m.start()] + " " + base[m.end():]
    e = EP_RE.search(base) or EP2_RE.search(base)
    if e:
        ep = int(e.group(1))
        base = base[:e.start()] + " " + base[e.end():]
    t = re.sub(r"\s+", " ", base).strip(TRIM)
    low = t.lower()
    for pre in (series.lower(), re.sub(r"^the ", "", series.lower())):
        if low.startswith(pre):
            t = t[len(pre):].strip(TRIM)
            break
    return date, ep, (t if re.search(r"[A-Za-z]", t) else "")


def entry(e):
    if isinstance(e, str):
        return e, e
    return e["series"], e.get("query", e["series"])


def find(series, query):
    q = 'collection:oldtimeradio AND title:("%s")' % query
    qs = urllib.parse.urlencode([("q", q), ("fl[]", "identifier"), ("fl[]", "title"),
                                 ("rows", 150), ("output", "json")])
    d = fetch("https://archive.org/advancedsearch.php?" + qs)
    docs = ((d or {}).get("response") or {}).get("docs", [])
    key = re.sub(r"^the ", "", norm(series))
    hits = [x for x in docs if key in norm(str(x.get("identifier", "")) + " " + str(x.get("title", "")))]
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


def candidates(configured):
    qs = urllib.parse.urlencode([("q", "collection:oldtimeradio"), ("fl[]", "identifier"), ("fl[]", "title"),
                                 ("fl[]", "downloads"), ("sort[]", "downloads desc"),
                                 ("rows", 100), ("output", "json")])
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
    catalog, rows, samples, configured = {}, [], {}, []
    tot = {"eps": 0, "date": 0, "ep": 0, "title": 0, "tag": 0}
    lines = []
    for ch, entries in cfg.items():
        catalog[ch] = []
        lines += ["## " + ch, "", "| Series | Items | Episodes | Air date | Ep. no. | Clean title | Tag title | Item description |",
                  "|---|---|---|---|---|---|---|---|"]
        for e in entries:
            series, query = entry(e)
            configured.append(series)
            hits, raw = find(series, query)
            seen, eps, short, descs = set(), [], 0, 0
            c = {"date": 0, "ep": 0, "title": 0, "tag": 0}
            miss = []
            for lst, sk, hd in fetch_items(hits):
                short += sk
                descs += 1 if hd else 0
                for r in lst:
                    date, ep, title = parse_name(r["stem"], series)
                    final = title or r["tag"] or r["stem"].rsplit("/", 1)[-1].replace("_", " ")
                    k = (date or "") + norm(final)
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
            time.sleep(0.5)
        lines += ["", "Channel total: %d episodes" % len(catalog[ch]), ""]
    head = ["# Catalog report", "",
            "Overall: %d episodes. Air date parsed for %s, episode number for %s, clean title for %s, "
            "embedded tag title for %s." % (tot["eps"], pct(tot["date"], tot["eps"]), pct(tot["ep"], tot["eps"]),
                                             pct(tot["title"], tot["eps"]), pct(tot["tag"], tot["eps"])),
            "", "Series marked CHECK need a different search query in channels.json.", ""]
    tail = ["## Filenames where no air date could be read (up to 3 per series)", ""]
    for s, m in samples.items():
        tail.append("- %s: %s" % (s, "; ".join(m)))
    tail += ["", "## Popular items in the collection not on any channel yet", ""]
    tail += ["- " + x for x in candidates(configured)]
    with open("app/src/main/assets/catalog.json", "w") as f:
        json.dump({"channels": catalog}, f)
    with open("catalog_report.md", "w") as f:
        f.write("\n".join(head + lines + tail))
    print("\n".join(head + lines + tail))


if __name__ == "__main__":
    main()
