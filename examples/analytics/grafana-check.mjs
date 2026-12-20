// Asks Grafana for each panel of the provisioned dashboard and checks that its events add up to the rows loaded.
// Usage: node grafana-check.mjs <grafana-url> [rows]; signs in with Grafana's first login, admin/admin.
import { readFile } from 'node:fs/promises';

if (process.argv.length < 3 || process.argv.length > 4) {
    throw new Error('Usage: node grafana-check.mjs <grafana-url> [rows]');
}
const base = new URL(process.argv[2]);
const rowCount = Number(process.argv[3] ?? 3600);
const auth = { Authorization: 'Basic ' + Buffer.from('admin:admin').toString('base64') };
const dashboard = JSON.parse(await readFile(new URL('./grafana/dashboards/cdb.json', import.meta.url), 'utf8'));

async function call(path, body) {
    const response = await fetch(new URL(path, base), {
        method: body ? 'POST' : 'GET',
        body: body && JSON.stringify(body),
        headers: { ...auth, 'Content-Type': 'application/json' },
        signal: AbortSignal.timeout(30_000),
    });
    const text = await response.text();
    if (!response.ok) {
        throw new Error(path + ' returned HTTP ' + response.status + ': ' + text);
    }
    return JSON.parse(text);
}

// Grafana takes a few seconds to start and provision: retry its health check for up to 120 seconds
for (const deadline = Date.now() + 120_000; ;) {
    try {
        if ((await call('/api/health')).database === 'ok') {
            break;
        }
    } catch (error) {
        if (Date.now() > deadline) {
            throw error;
        }
    }
    await new Promise(resolve => setTimeout(resolve, 1000));
}

await call('/api/dashboards/uid/' + dashboard.uid);
for (const panel of dashboard.panels) {
    const answer = await call('/api/ds/query', {
        from: String(Date.parse(dashboard.time.from)),
        to: String(Date.parse(dashboard.time.to)),
        queries: panel.targets.map(target => ({ ...target, datasource: panel.datasource })),
    });
    let rows = 0;
    let events = 0;
    for (const [refId, result] of Object.entries(answer.results)) {
        if (result.error || result.status !== 200) {
            throw new Error(panel.title + ' query ' + refId + ' failed: ' + (result.error ?? result.status));
        }
        for (const frame of result.frames) {
            const index = frame.schema.fields.findIndex(field => field.name === 'events');
            const values = frame.data.values[index] ?? [];
            rows += values.length;
            events += values.reduce((sum, value) => sum + value, 0);
        }
    }
    if (events !== rowCount) {
        throw new Error(panel.title + ' counted ' + events + ' of ' + rowCount + ' events');
    }
    console.log(JSON.stringify({ panel: panel.title, rows, events }));
}
