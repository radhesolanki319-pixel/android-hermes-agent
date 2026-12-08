"""Mirror test — Kadam 8 CronSchedule ka cron next-run algorithm.

Do aazaad implementations:
  1. stepping: Kotlin CronFields.nextAfter ka seedha anuvaad (field-stepping).
  2. brute: har minute aage badh kar match karna (seedha, dheema, sahi).

Dono ko kai exprs x anchors par milao. Brute-force hi sach hai;
agreement ka matlab stepping logic sahi hai.
Timezone: Asia/Kolkata (user ka zone, IST — DST nahi).
"""
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

IST = ZoneInfo("Asia/Kolkata")

MONTH_NAMES = {"jan":1,"feb":2,"mar":3,"apr":4,"may":5,"jun":6,
               "jul":7,"aug":8,"sep":9,"oct":10,"nov":11,"dec":12}
DOW_NAMES = {"sun":0,"mon":1,"tue":2,"wed":3,"thu":4,"fri":5,"sat":6}

def parse_field(text, lo, hi, names=None):
    out = set()
    for piece in text.split(","):
        sp = piece.split("/")
        rng, step = sp[0], int(sp[1]) if len(sp) > 1 else 1
        if rng == "*":
            a, b = lo, hi
        elif "-" in rng:
            x, y = rng.split("-")
            a = names[x.lower()] if names and x.lower() in names else int(x)
            b = names[y.lower()] if names and y.lower() in names else int(y)
        else:
            a = names[rng.lower()] if names and rng.lower() in names else int(rng)
            b = a
        v = a
        while v <= b:
            assert lo <= v <= hi, f"{v} out of {lo}-{hi}"
            out.add(v)
            v += step
    return out

class Fields:
    def __init__(self, expr):
        p = expr.split()
        assert len(p) == 5, expr
        self.minutes = parse_field(p[0], 0, 59)
        self.hours = parse_field(p[1], 0, 23)
        self.dom = parse_field(p[2], 1, 31)
        self.months = parse_field(p[3], 1, 12, MONTH_NAMES)
        self.dow = {0 if v == 7 else v for v in parse_field(p[4], 0, 7, DOW_NAMES)}
        self.dom_r = p[2] != "*"
        self.dow_r = p[4] != "*"

    def matches(self, dt):
        if dt.month not in self.months:
            return False
        dom_m = dt.day in self.dom
        dow_m = (dt.weekday() + 1) % 7 in self.dow  # Mon=0 -> cron 1; Sun=6 -> 0
        if self.dom_r and self.dow_r:
            day = dom_m or dow_m
        elif self.dom_r:
            day = dom_m
        elif self.dow_r:
            day = dow_m
        else:
            day = True
        return day and dt.hour in self.hours and dt.minute in self.minutes

    def next_stepping(self, after):
        cand = (after + timedelta(minutes=1)).replace(second=0, microsecond=0)
        limit = cand + timedelta(days=366 * 5)
        while cand <= limit:
            if cand.month not in self.months:
                # Kotlin jaisa: plusMonths(1).withDayOfMonth(1) — ek mahina.
                y, m = cand.year, cand.month
                if m == 12:
                    y, m = y + 1, 1
                else:
                    m += 1
                cand = cand.replace(year=y, month=m, day=1, hour=0, minute=0)
                continue
            if not self._day_ok(cand):
                cand = (cand + timedelta(days=1)).replace(hour=0, minute=0)
                continue
            if cand.hour not in self.hours:
                cand = (cand + timedelta(hours=1)).replace(minute=0)
                continue
            if cand.minute not in self.minutes:
                cand = cand + timedelta(minutes=1)
                continue
            return cand
        return None

    def _day_ok(self, dt):
        dom_m = dt.day in self.dom
        dow_m = (dt.weekday() + 1) % 7 in self.dow
        if self.dom_r and self.dow_r:
            return dom_m or dow_m
        if self.dom_r:
            return dom_m
        if self.dow_r:
            return dow_m
        return True

    def next_brute(self, after):
        cand = (after + timedelta(minutes=1)).replace(second=0, microsecond=0)
        limit = cand + timedelta(days=366 * 5)
        while cand <= limit:
            if self.matches(cand):
                return cand
            cand += timedelta(minutes=1)
        return None


EXPRS = [
    "0 9 * * *",
    "30 7 * * 1-5",
    "0 0 1 * *",
    "*/15 * * * *",
    "0 9 * * 1,3,5",
    "0 0 * * 0",
    "45 23 * * *",
    "0 12 29 2 *",
    "0 0 31 1 *",
    "30 4 1,15 * *",
    "0 9 * * MON-FRI",
    "0 6 * JAN *",
    "0 0 * * 5",
    "15 10-12 * * *",
    "0 */2 * * *",
    "59 23 28-31 * *",
    "0 0 29 2 *",
]
ANCHORS = [
    datetime(2026, 12, 8, 11, 54, tzinfo=IST),   # Tue, run ke waqt
    datetime(2026, 12, 8, 9, 0, tzinfo=IST),     # exact match waqt
    datetime(2026, 12, 8, 8, 59, tzinfo=IST),
    datetime(2026, 12, 6, 23, 59, tzinfo=IST),   # Sunday raat
    datetime(2026, 12, 31, 23, 59, tzinfo=IST),  # saal ka aakhri minute
    datetime(2027, 2, 27, 12, 0, tzinfo=IST),    # leap saal ke paas
    datetime(2028, 2, 28, 12, 0, tzinfo=IST),    # leap day se pehle
    datetime(2026, 1, 31, 0, 0, tzinfo=IST),     # mahine ka aakhri
    datetime(2026, 6, 15, 10, 14, tzinfo=IST),
    datetime(2026, 12, 8, 11, 54, 30, tzinfo=IST),
]

fails = 0
for expr in EXPRS:
    f = Fields(expr)
    for anchor in ANCHORS:
        s = f.next_stepping(anchor)
        b = f.next_brute(anchor)
        if s != b:
            fails += 1
            print(f"MISMATCH {expr!r} after {anchor}: stepping={s} brute={b}")
        else:
            # sanity: brute result asal me match karta hai, aur `after` ke baad hai
            assert b is None or (b > anchor and f.matches(b)), (expr, anchor, b)
print(f"cron next-run: {len(EXPRS)*len(ANCHORS)} cases, fails={fails}")

# Parser ke natural-phrase / duration hisse ka check (Kotlin parse ke
# expected outputs — asal jobs.py ke niyam se haath se nikale).
def natural_to_cron(rest):
    # sirf test ke liye chhota anuvaad — Kotlin jaisa hi niyam
    wd = {"sunday":"0","sun":"0","monday":"1","mon":"1","tuesday":"2","tue":"2",
          "tues":"2","wednesday":"3","wed":"3","weds":"3","thursday":"4","thu":"4",
          "thur":"4","thurs":"4","friday":"5","fri":"5","saturday":"6","sat":"6"}
    ds = {"day":"*","daily":"*","everyday":"*","weekday":"1-5","weekdays":"1-5",
          "weekend":"0,6","weekends":"0,6"}
    toks = rest.lower().replace(",", " ").split()
    dow = ds.get(toks[0])
    idx = 1
    if dow is None:
        days, idx = [], len(toks)
        for i, t in enumerate(toks):
            if t == "and":
                continue
            m = wd.get(t)
            if m is None:
                idx = i
                break
            if m not in days:
                days.append(m)
        if not days:
            return None
        dow = ",".join(days)
    tt = toks[idx:]
    if tt and tt[0] == "at":
        tt = tt[1:]
    if not tt:
        return None
    t = "".join(tt)
    if t in ("noon", "midday"):
        h, m = 12, 0
    elif t == "midnight":
        h, m = 0, 0
    else:
        import re
        mm = re.match(r"^(\d{1,2})(?::(\d{2}))?(am|pm)?$", t)
        if not mm:
            return None
        h, m = int(mm.group(1)), int(mm.group(2) or 0)
        if mm.group(3):
            h = h % 12 + (12 if mm.group(3) == "pm" else 0)
    return f"{m} {h} * * {dow}"

cases = {
    "monday 9am": "0 9 * * 1",
    "weekdays at 9am": "0 9 * * 1-5",
    "everyday at 7:30am": "30 7 * * *",
    "monday, wednesday at 9am": "0 9 * * 1,3",
    "weekend at noon": "0 12 * * 0,6",
    "day at 14:00": "0 14 * * *",
    "friday at midnight": "0 0 * * 5",
    "tuesday and thursday at 6pm": "0 18 * * 2,4",
}
bad = 0
for inp, want in cases.items():
    got = natural_to_cron(inp)
    if got != want:
        bad += 1
        print(f"NATURAL MISMATCH {inp!r}: got {got!r} want {want!r}")
print(f"natural phrases: {len(cases)} cases, fails={bad}")
print("MIRROR DONE")
