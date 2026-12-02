"""Builds app/src/main/assets/catalog.json from the Internet Archive and writes catalog_report.md.
Channel membership is curated here by series. Edit the lists, then re-run the workflow."""
import json, re, time, urllib.parse, urllib.request

CHANNELS = {
    "horror": ["Lights Out", "Inner Sanctum", "Quiet Please", "The Hermit's Cave"],
    "scifi": ["X Minus One", "Dimension X", "2000 Plus", "Escape"],
    "detective": ["Sam Spade", "Philip Marlowe", "Yours Truly Johnny Dollar", "Nero Wolfe", "Richard Diamond"],
    "police": ["Dragnet", "Gang Busters", "Broadway Is My Beat", "Calling All Cars"],
    "comedy": ["Jack Benny", "Fibber McGee and Molly", "Burns and Allen", "Fred Allen"],
    "drama": ["Lux Radio Theatre", "Cavalcade of America", "Screen Guild Theater"],
    "mystery": ["The Shadow", "Suspense", "Mr Keen Tracer of Lost Persons", "The Whistler"],
}
MIN_S, MAX_S, MAX_ITEMS, MAX_EPS = 480, 3900, 20, 250
UA = {"User-Agent": "RadioChannelsBuilder/1.0 (personal, non-commercial)"}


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


def find(series):
    q = 'collection:oldtimeradio AND title:("%s")' % series
    qs = urllib.parse.urlencode([("q", q), ("fl[]", "identifier"), ("fl[]", "title"),
                                 ("rows", 60), ("output", "json")])
    d = fetch("https://archive.org/advancedsearch.php?" + qs)
    docs = ((d or {}).get("response") or {}).get("docs", [])
    key = re.sub(r"^the ", "", norm(series))
    hits = [x for x in docs if key in norm(str(x.get("identifier", "")) + " " + str(x.get("title", "")))]
    return hits[:MAX_ITEMS], len(docs)


def episodes(ident):
    md = fetch("https://archive.org/metadata/" + ident)
    out, skipped = {}, 0
    for f in (md or {}).get("files", []):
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
        t = (f.get("title") or stem.rsplit("/", 1)[-1]).replace("_", " ").strip()
        url = "https://archive.org/download/%s/%s" % (ident, urllib.parse.quote(n))
        out[stem] = (t, url, d)
    return list(out.values()), skipped


catalog, report = {}, ["# Catalog report", "", "Series with 0 episodes need a different search query or a manual identifier.", ""]
for ch, series_list in CHANNELS.items():
    catalog[ch] = []
    report.append("## " + ch)
    for series in series_list:
        hits, raw = find(series)
        seen, eps, short = set(), [], 0
        for h in hits:
            lst, sk = episodes(h["identifier"])
            short += sk
            for t, u, d in lst:
                k = norm(t)
                if k in seen or len(eps) >= MAX_EPS:
                    continue
                seen.add(k)
                eps.append({"s": series, "t": t, "u": u, "d": d})
            time.sleep(0.5)
        catalog[ch] += eps
        flag = "  **CHECK: none found**" if not eps else ("  (few)" if len(eps) < 15 else "")
        report.append("- %s: %d search results, %d items matched, %d episodes kept, %d dropped for length%s"
                      % (series, raw, len(hits), len(eps), short, flag))
        time.sleep(0.5)
    report.append("- Channel total: %d episodes" % len(catalog[ch]))
    report.append("")

with open("app/src/main/assets/catalog.json", "w") as f:
    json.dump({"channels": catalog}, f)
with open("catalog_report.md", "w") as f:
    f.write("\n".join(report))
print("\n".join(report))
