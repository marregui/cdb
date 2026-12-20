import { readFile } from 'node:fs/promises';
import { performance } from 'node:perf_hooks';

// The server's URL is required: no default, so a run never reaches a server it was not pointed at.
if (process.argv.length < 3 || process.argv.length > 4) {
    throw new Error('Usage: node benchmark.mjs <cdb-url> [rows from 1 to 1000000]');
}
const base = new URL(process.argv[2]);
const rowCount = Number(process.argv[3] ?? 3600);
if (!Number.isInteger(rowCount) || rowCount < 1 || rowCount > 1_000_000) {
    throw new Error('Usage: node benchmark.mjs <cdb-url> [rows from 1 to 1000000]');
}

const secret = process.env.CDB_SECRET;
const queries = JSON.parse(await readFile(new URL('./grafana/dashboards/cdb.json', import.meta.url), 'utf8'))
    .panels.map(panel => ({ name: panel.title, sql: panel.targets[0].rawSql }));

async function request(path, body) {
    const response = await fetch(new URL(path, base), {
        method: 'POST',
        body,
        headers: secret ? { Authorization: 'Bearer ' + secret } : {},
        signal: AbortSignal.timeout(60_000),
    });
    const text = await response.text();
    if (!response.ok) {
        throw new Error(path.split('?')[0] + ' returned HTTP ' + response.status + ': ' + text);
    }
    return { status: response.status, text };
}

// POST /query: the statement in the body, no URL encoding; at most 100,000 rows back
async function query(sql) {
    const { text } = await request('/query?limit=100000', JSON.stringify({ sql }));
    return JSON.parse(text);
}

// A server started a moment ago may not listen yet: retry refused or reset connections for up to 60 seconds
for (const deadline = Date.now() + 60_000; ;) {
    try {
        await query('SELECT 1');
        break;
    } catch (error) {
        if (!(error instanceof TypeError) || Date.now() > deadline) {
            throw error;
        }
        await new Promise(resolve => setTimeout(resolve, 500));
    }
}

await query('CREATE TABLE cdb_analytics_demo (ts TIMESTAMP, latency DOUBLE, payload JSON) TIMESTAMP(ts) PARTITION BY DAY');

// POST /ingest/<table>: one JSON object per line; `ts` is the row's time, in seconds here
const firstSecond = Date.parse('2026-06-01T00:00:00Z') / 1000;
const batchSize = 10_000;
let ingestMs = 0;
for (let offset = 0; offset < rowCount; offset += batchSize) {
    const lines = [];
    for (let index = offset; index < Math.min(offset + batchSize, rowCount); index++) {
        lines.push(JSON.stringify({
            ts: firstSecond + index,
            latency: (40 + (index * 17) % 161) / 10,
            payload: { service: ['api', 'worker', 'web'][index % 3] },
        }));
    }
    const start = performance.now();
    const { status } = await request('/ingest/cdb_analytics_demo?precision=s&durable=true&create=false',
        lines.join('\n') + '\n');
    if (status !== 204) {
        throw new Error('Expected HTTP 204 from ingest, got ' + status);
    }
    ingestMs += performance.now() - start;
}

const count = await query('SELECT count(*) FROM cdb_analytics_demo');
if (count.dataset?.[0]?.[0] !== rowCount) {
    throw new Error('Ingested row count differs from the requested count');
}

console.log(JSON.stringify({
    operation: 'durable HTTP ingest',
    rows: rowCount,
    elapsedMs: ingestMs,
    rowsPerSecond: rowCount * 1000 / ingestMs,
}));
for (const { name, sql } of queries) {
    const warmup = await query(sql);
    const total = warmup.dataset.reduce((sum, row) => sum + row.at(-1), 0);
    if (total !== rowCount) {
        throw new Error(name + ' covered ' + total + ' of ' + rowCount + ' rows');
    }

    const samplesMs = [];
    for (let sample = 0; sample < 5; sample++) {
        const start = performance.now();
        const result = await query(sql);
        samplesMs.push(performance.now() - start);
        if (JSON.stringify(result.dataset) !== JSON.stringify(warmup.dataset)) {
            throw new Error(name + ' returned a different result on repetition ' + (sample + 1));
        }
    }

    const medianMs = [...samplesMs].sort((a, b) => a - b)[2];
    console.log(JSON.stringify({ operation: name, resultRows: warmup.dataset.length, medianMs, samplesMs }));
}
