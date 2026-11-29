# Challenges faced

Problems hit while building the project, what caused them, and what was done. Newest first.

## Search slows down at 500,000 rows (benchmark, nothing built yet)

**Setup**
A throwaway Postgres with the real migrations and the real endpoint, loaded with 500,000 reports: 100,000 for one firm
("EAK Investments") mixed in with 400,000 spread over 20 other firms. The current indexes are the primary key and the
unique `(firm, trade_ref_id)`. This is a what-if: the real data is about 10,000 rows, where every search is a few
milliseconds. The numbers are from Docker on a laptop, so the absolute times will differ on a server; the shapes won't.

**Symptom**
| Request | Time |
|---|---|
| `firm=EAK Investments`, page 0 (also deep pages and other sorts) | about 0.45 s |
| Firm text with no matches | 0.78 s |
| One trade reference (a single row) | 1.1 to 1.4 s |
| No filter | 0.29 s |
| Summary for the firm | 0.5 to 0.75 s |

That is above the "almost no lag" requirement.

**Cause**
- The search `lower(firm) like '%text%'` cannot use a normal index, so each query scans the whole table.
- Each request runs two queries, the page and the total count ("Page 1 of 2000"), and both are full scans of about 210 ms.
  The count is roughly half of every request.
- The summary endpoint runs two more aggregate queries.

**What I tried**
Trigram indexes (`pg_trgm`, GIN on `lower(firm)` and `lower(trade_ref_id)`), in the throwaway database only:
| Request | Before | After |
|---|---|---|
| Firm text with no matches | 0.78 s | 0.20 s |
| One trade reference | 1.1 s | 0.30 s |
| Summary for the firm | 0.5 s | 0.29 s |
| `firm=EAK Investments` (20% of rows) | 0.45 s | 0.65 s, slower |
| No filter | 0.29 s | 2.05 s, much slower |

The two regressions have different causes:
- The firm that owns 20% of the table: an index cannot beat a scan when a fifth of the rows match.
- No filter: my "no filter means the pattern `%`" trick leaves two `like '%%'` conditions in every query. With the
  indexes present, the planner then stopped walking the id index and the page query took 1.75 s instead of under a
  millisecond. Postgres saw the real query as a parameterized statement, so it could not tell the pattern matches everything.

**Decision**
Not built, because at today's data size it isn't needed. The planned fixes, in order:
1. Drop the exact total count (fetch one extra row to know whether a next page exists), or cache it. Saves about half of
   a filtered search and almost all of the no-filter case.
2. Add each filter condition only when the user typed something, instead of always passing `%`. This is required before
   adding trigram indexes.
3. Add the trigram indexes, which help the selective searches (a single trade reference, a rare firm).
4. Cache the summary for a few seconds.

**Lesson**
- Measure before optimizing: the index that sped up three cases made two others worse.
- An "always pass a value" shortcut that keeps the SQL simple can block the planner once indexes exist.
- The exact total count is easy to add and costly to keep; most UIs do not need it.

## Two overlapping bulk creates could deadlock

**Symptom**
Reasoning about the bulk create showed that two requests with the same keys in opposite order could
block each other. A test then proved it: on the first round, Postgres aborted one batch with
`deadlock detected ... while inserting index tuple ... in relation "uq_trade_report_firm_ref"`. Spring turned that into a
`CannotAcquireLockException`, which the handler would return as a 500.

**Cause**
- A batch inserts its rows one after another, in request order. A single flush is not one atomic step in the
  database: each insert takes a lock on its key in the unique index until the transaction ends.
- An insert for a key that another unfinished transaction already inserted must wait, because Postgres cannot say
  "duplicate or not" until that transaction commits or rolls back.
- Batch A (keys 1, 2) and batch B (keys 2, 1) each held a key the other needed: a circular wait.

**Fix**
Insert in a fixed key order (firm, then tradeRefId). Every batch now locks in the same order, so the second one just
waits for the first and then fails cleanly on the unique index with a 409. The response and the outbox events still
follow the request order (positions are tracked, so each event keeps its own user).

**Evidence**
`TradeReportBulkConcurrencyTest` runs two opposite-order batches at once against real Postgres, five rounds. It failed
on round 0 before the fix and passes after it.

**Lesson**
- A unique constraint is a rule about committed data. Two uncommitted inserts of the same key wait for each other.
- When one request takes several locks, take them in a consistent order.
- The H2 tests could never have shown this: the lock waits exist only in the real database.

## Dashboard showed the old version after a rebuild (browser cached `index.html`)

**Symptom**
After the backend changed `GET /getReports` to return a page object, the dashboard sat on "Loading..."
and the console showed `this.reports.map is not a function` from `get firms`. That getter only exists in the
old client code, so the old app was still running against the new backend. The app only appeared to work
after opening DevTools with the Network tab open.

**Cause**
- The client is built into an nginx container. Every build gives the JS and CSS files new names
  (for example `main-AVB7MBMC.js` became `main-TQNCEHIQ.js`).
- Only `index.html` tells the browser which file names to load. The browser had cached `index.html`,
  so a normal refresh kept loading the old bundle.
- Opening DevTools with "Disable cache" on made the browser fetch everything again, which is why the
  new version showed up.
- The container itself was already up to date. Restarting it would not have helped.

**Fix**
`nginx/default.conf` now sends `Cache-Control: no-cache` for `index.html`, so the browser checks it on
every load and sees the new bundle name. Verified with `curl -I`: both `/` and an unknown path (which
falls back to `index.html`) return the header. The hashed JS and CSS files stay cacheable, because
their names change whenever their content changes.

**Lesson**
- A single-page app has one file that must never be cached blindly: `index.html`.
- Rebuilding the image is not the same as restarting it: `docker compose up -d --build`.
- When the front end and the backend change an API together, an old cached client against a new
  backend shows up as a confusing runtime error rather than a clean failure. Checking the bundle name in
  the Network tab shows straight away which version is running.
