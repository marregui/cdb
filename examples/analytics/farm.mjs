// A simulated wind farm that writes to cdb: a day of history first, then every turbine once a second until stopped.
// Usage: node farm.mjs <cdb-url> <secret-file>; FARM_HOURS sets the hours of history (24, at most 48).
// Every value is a function of the time and the turbine, so a restart carries on where the farm would be by then.
import { readFile, writeFile } from 'node:fs/promises';

if (process.argv.length !== 4) {
    throw new Error('Usage: node farm.mjs <cdb-url> <secret-file>');
}
const base = new URL(process.argv[2]);
let hours = Number(process.env.FARM_HOURS ?? 24);
if (!(hours > 0 && hours <= 48)) {
    throw new Error('FARM_HOURS is a number above 0 and at most 48');
}

const TURBINES = Array.from({ length: 24 }, (_, i) => 'T' + String(i + 1).padStart(2, '0'));
const HISTORY_STEP_MS = 2_000;
const RATED_KW = 4_200;
const LIMIT_C = 95;
const COOL_C = 90;
const HOUR = 3_600_000;
const FAULT_EVERY_MS = HOUR / 3;
const FAULT_MS = HOUR;
const STOP_MS = HOUR / 6;
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const round = (value, digits) => Number(value.toFixed(digits));
const clamp = (value, low, high) => Math.min(high, Math.max(low, value));

// a repeatable number from 0 to 1 for a pair of whole numbers
function noise(a, b) {
    let h = Math.imul(a ^ 0x9e3779b9, 0x85ebca6b) ^ Math.imul(b + 0x7f4a7c15, 0xc2b2ae35);
    h = Math.imul(h ^ (h >>> 15), 0x2c1b3c6d);
    return ((h ^ (h >>> 13)) >>> 0) / 2 ** 32;
}

// wind in m/s: slow weather that crosses the farm from the first turbine to the last, and gusts of each turbine's own
function wind(t, i) {
    const m = t / 60_000 - i * 1.5;
    return clamp(9 + 2.6 * Math.sin(m / 171) + 1.5 * Math.sin(m / 47 + 1) + 0.8 * Math.sin(m / 13 + 2)
        + 0.5 * Math.sin(t / 9_000 + i * 2.1) + 0.7 * (noise(Math.floor(t / 1000), i) - 0.5), 0, 24);
}

// everything before `start` is history, `hours` of it
let start;
// each turbine's reading before the one being made
let last;
// firmware 2.0 reaches the even turbines one by one, from the middle of the history on
const upgradedAt = i => (i % 2 === 1 ? start - hours * HOUR / 2 + i * 5 * 60_000 : Infinity);

// the turbine whose cooling fails in round `n`: each once in 24 rounds, from another first one each time
function failing(n) {
    const count = TURBINES.length;
    return (n * 7 + Math.floor(noise(Math.floor(n / count), 7) * count)) % count;
}

// how far a gearbox is into overheating, 0 to 1, and whether the turbine has tripped: every 20 minutes the cooling of
// another turbine starts to fail; it warms a little more each minute, trips after an hour and stands still for ten
function fault(t, i) {
    const last = Math.floor(t / FAULT_EVERY_MS);
    let heat = 0;
    let tripped = false;
    for (let n = last; n * FAULT_EVERY_MS > t - FAULT_MS - STOP_MS; n--) {
        if (i === failing(n)) {
            const since = t - n * FAULT_EVERY_MS;
            heat = Math.max(heat, since < FAULT_MS ? since / FAULT_MS : 1 - (since - FAULT_MS) / STOP_MS);
            tripped ||= since >= FAULT_MS;
        }
    }
    return { heat, tripped };
}

function reading(t, i) {
    const v = wind(t, i);
    const { heat, tripped } = fault(t, i);
    const curve = clamp((v ** 3 - 27) / (12.5 ** 3 - 27), 0, 1);
    const gain = t >= upgradedAt(i) ? 1.07 : 1;
    const load = tripped ? 0 : Math.min(1, curve * gain * (0.985 + 0.03 * noise(Math.floor(t / 1000), i + 100)));
    return {
        ts: t,
        turbine: TURBINES[i],
        wind: round(v, 2),
        rpm: round(tripped ? 0 : 4 + 8.5 * Math.sqrt(load), 2),
        power_kw: round(load * RATED_KW, 1),
        gearbox_c: round(46 + 20 * curve * (1 - heat) + 52 * heat + 1.5 * noise(Math.floor(t / 5000), i + 200), 1),
        vibration: round(0.8 + 1.2 * curve + 4 * heat + 0.3 * noise(Math.floor(t / 1000), i + 300), 2),
    };
}

// the turbines whose warning is raised: one warning until the gearbox is below COOL_C again
let hot = new Set();

// the documents a turbine's controller sends when something changes between two readings
function events(before, now, i) {
    const documents = [];
    const add = (severity, code, detail, tags) =>
        // a millisecond apart, as the table keeps one event per time and turbine
        documents.push({ ts: now.ts + documents.length, turbine: now.turbine, doc: { severity, code, detail, tags } });
    if (now.gearbox_c < COOL_C) {
        hot.delete(i);
    } else if (now.gearbox_c >= LIMIT_C && !hot.has(i)) {
        hot.add(i);
        add('warning', 'GEARBOX_HOT', { temp_c: now.gearbox_c, limit_c: LIMIT_C }, ['gearbox', 'temperature']);
    }
    if (before.rpm > 0 && now.rpm === 0) {
        add('critical', 'TRIPPED', { temp_c: now.gearbox_c, vibration: now.vibration }, ['gearbox', 'shutdown']);
    }
    if (before.rpm === 0 && now.rpm > 0) {
        add('info', 'RESTARTED', { temp_c: now.gearbox_c }, ['operation']);
    }
    if (before.ts < upgradedAt(i) && now.ts >= upgradedAt(i)) {
        add('info', 'FIRMWARE', { from: '1.4', to: '2.0' }, ['firmware']);
    }
    return documents;
}

let secret;
async function post(path, body) {
    const response = await fetch(new URL(path, base), {
        method: 'POST', body, headers: { Authorization: 'Bearer ' + secret }, signal: AbortSignal.timeout(60_000),
    });
    const text = await response.text();
    if (!response.ok) {
        throw new Error(path + ' returned HTTP ' + response.status + ': ' + text);
    }
    return text && JSON.parse(text);
}
const sql = statement => post('/query', statement);
const lines = rows => rows.map(row => JSON.stringify(row)).join('\n');
const ingest = async (table, rows) => rows.length && post('/ingest/' + table, lines(rows));

// cdb writes its secret on its first start, then opens its port
for (const deadline = Date.now() + 60_000; ;) {
    try {
        secret = (await readFile(process.argv[3], 'utf8')).trim();
        await sql('SELECT 1');
        break;
    } catch (error) {
        if (Date.now() > deadline) {
            throw error;
        }
        await pause(500);
    }
}

await sql(`CREATE TABLE IF NOT EXISTS readings (ts TIMESTAMP, turbine SYMBOL, wind DOUBLE, rpm DOUBLE, power_kw DOUBLE,
    gearbox_c DOUBLE, vibration DOUBLE) TIMESTAMP(ts) PARTITION BY HOUR TTL 3 DAYS
    COMPRESSION ON DEDUP UPSERT KEYS(ts, turbine)`);
await sql(`CREATE TABLE IF NOT EXISTS firmware (ts TIMESTAMP, turbine SYMBOL, version SYMBOL)
    TIMESTAMP(ts) PARTITION BY MONTH DEDUP UPSERT KEYS(ts, turbine)`);
await sql(`CREATE TABLE IF NOT EXISTS events (ts TIMESTAMP DESIGNATED PARTITION BY DAY, turbine SYMBOL,
    doc JSON SCHEMA ({
    "type":"object", "required":["severity","code"],
    "properties":{"severity":{"enum":["info","warning","critical"]}, "code":{"type":"string"},
                  "tags":{"type":"array","items":{"type":"string"}}}}))
    DEDUP UPSERT KEYS(ts, turbine)`);
await sql('CREATE TABLE IF NOT EXISTS farm (ts TIMESTAMP, hours DOUBLE) TIMESTAMP(ts) PARTITION BY MONTH');

const known = (await sql('SELECT min(ts) AS first FROM firmware')).dataset[0][0];
const began = async () => (await sql('SELECT ts, hours FROM farm ORDER BY ts LIMIT 1')).dataset[0];
if (!await began()) {
    const filled = await Promise.all(['readings', 'events'].map(async table =>
        (await sql('SELECT count() FROM ' + table)).dataset[0][0] > 0));
    if (known === null && filled.includes(true)) {
        throw new Error('this cdb has its own readings or events; give the farm a cdb without tables of these names');
    }
    // a farm with firmware and without this row is from before the row was written
    const first = known === null ? Math.floor(Date.now() / HISTORY_STEP_MS) * HISTORY_STEP_MS
        : Date.parse(known) + hours * HOUR;
    await ingest('farm', [{ ts: first, hours }]);
}
// a farm keeps the hours it was first started with, whatever FARM_HOURS says now
const begin = await began();
start = Date.parse(begin[0]);
hours = begin[1];
if (known === null) {
    const from = start - hours * HOUR;
    const begun = Date.now();
    let count = 0;
    last = TURBINES.map((_, i) => reading(from, i));
    const changes = [];
    // half an hour a request: 21,600 rows, about 3 MB; it replaces what a start that was cut short has written
    for (let t = from; t < start;) {
        const rows = [];
        for (const end = Math.min(start, t + HOUR / 2); t < end; t += HISTORY_STEP_MS) {
            const now = TURBINES.map((_, i) => reading(t, i));
            now.forEach((row, i) => changes.push(...events(last[i], row, i)));
            rows.push(...now);
            last = now;
        }
        await ingest('readings', rows);
        count += rows.length;
    }
    await ingest('events', changes);
    // written last: its rows say that the history is complete
    await ingest('firmware', [
        ...TURBINES.map(turbine => ({ ts: from, turbine, version: '1.4' })),
        ...TURBINES.map((turbine, i) => ({ ts: upgradedAt(i), turbine, version: '2.0' }))
            .filter(row => row.ts < Infinity).sort((a, b) => a.ts - b.ts),
    ]);
    console.log(JSON.stringify({ history: count, hours, seconds: round((Date.now() - begun) / 1000, 1) }));
} else {
    // go through the last fault again without writing, to know which warnings were raised already
    const now = Math.floor(Date.now() / 1000) * 1000;
    last = TURBINES.map((_, i) => reading(now - FAULT_MS - STOP_MS, i));
    for (let t = now - FAULT_MS - STOP_MS; t <= now; t += 1000) {
        const next = TURBINES.map((_, i) => reading(t, i));
        next.forEach((row, i) => events(last[i], row, i));
        last = next;
    }
}
// sums and a count, not averages: a chart with wider buckets can add them up and still be exact
await sql(`CREATE MATERIALIZED VIEW IF NOT EXISTS farm_minute REFRESH ON COMMIT PARTITION BY DAY AS
    SELECT ts, sum(power_kw) AS power_sum, sum(wind) AS wind_sum, count() AS readings
    FROM readings SAMPLE BY 1m`);
await writeFile('/tmp/farm-ready', '');

for (let t = 0; ;) {
    // the next second not written yet; a timer can fire a millisecond early, so the clock is not asked again after it
    t = Math.max(t, Math.floor(Date.now() / 1000) * 1000) + 1000;
    await pause(t - Date.now());
    const now = TURBINES.map((_, i) => reading(t, i));
    const warned = new Set(hot);
    try {
        await ingest('readings', now);
        await ingest('events', now.flatMap((row, i) => events(last[i], row, i)));
        last = now;
    } catch (error) {
        // the next second reports what this one could not
        hot = warned;
        console.error(error.message);
    }
}
