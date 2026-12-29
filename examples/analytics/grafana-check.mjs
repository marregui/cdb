// Asks Grafana for every panel of the wind farm dashboard, checks what the panels must show, and that the farm is live.
// Usage: node grafana-check.mjs <grafana-url>
import { readFile } from 'node:fs/promises';

if (process.argv.length !== 3) {
    throw new Error('Usage: node grafana-check.mjs <grafana-url>');
}
const base = new URL(process.argv[2]);
const dashboard = JSON.parse(await readFile(new URL('./grafana/dashboards/wind-farm.json', import.meta.url), 'utf8'));

async function call(path, body) {
    const response = await fetch(new URL(path, base), {
        method: body ? 'POST' : 'GET',
        body: body && JSON.stringify(body),
        headers: { 'Content-Type': 'application/json' },
        signal: AbortSignal.timeout(30_000),
    });
    const text = await response.text();
    if (!response.ok) {
        throw new Error(path + ' returned HTTP ' + response.status + ': ' + text);
    }
    return JSON.parse(text);
}

// a panel's answer as one list of columns, { name, values }, over all its queries and frames
async function ask(panel) {
    const began = performance.now();
    const answer = await call('/api/ds/query', {
        from: String(Date.now() - 24 * 3_600_000),
        to: String(Date.now()),
        queries: panel.targets.map(target => ({ ...target, intervalMs: 120_000, maxDataPoints: 720 })),
    });
    const columns = [];
    for (const [refId, result] of Object.entries(answer.results)) {
        if (result.error || result.status !== 200) {
            throw new Error(panel.title + ' query ' + refId + ' failed: ' + (result.error ?? result.status));
        }
        for (const frame of result.frames) {
            frame.schema.fields.forEach((field, i) => columns.push({ name: field.name, values: frame.data.values[i] ?? [] }));
        }
    }
    const rows = Math.max(0, ...columns.map(column => column.values.length));
    console.log(JSON.stringify({ panel: panel.title, columns: columns.length, rows, ms: Math.round(performance.now() - began) }));
    return { columns, rows, first: columns[0]?.values[0] };
}

function expect(condition, message) {
    if (!condition) {
        throw new Error(message);
    }
}

await call('/api/dashboards/uid/' + dashboard.uid);
const answers = new Map();
for (const panel of dashboard.panels.filter(panel => panel.targets)) {
    const answer = await ask(panel);
    expect(answer.rows > 0, panel.title + ' is empty');
    answers.set(panel.title, answer);
}
const stored = answers.get('Readings stored').first;
expect(answers.get('Every turbine, now').rows === 24, 'not every turbine has a newest reading');
expect(answers.get('Turbines running').first >= 22, 'more than two turbines stand still');
const gain = answers.get('Gain from firmware 2.0').first;
expect(gain > 6 && gain < 8, 'firmware 2.0 gains ' + gain + ' %, the farm is made with 7 %');
const column = (title, name) => answers.get(title).columns.find(column => column.name === name).values;
// a gearbox at its limit of 95 degrees is there already: how long ago, the panel can only guess
const limits = column('Which gearbox fails next?', 'limit in');
const warm = column('Which gearbox fails next?', 'gearbox');
expect(limits.every((minutes, i) => warm[i] >= 95 || minutes > 0 && minutes < 120), 'a gearbox reaches its limit at a wrong time: ' + limits);
const likeness = column('How far ahead does T01 see?', 'likeness');
const ahead = column('How far ahead does T01 see?', 'later')[likeness.indexOf(Math.max(...likeness))];
expect(ahead === 34 || ahead === 35, 'the weather takes ' + ahead + ' minutes, the farm is made with 34.5');
const forecast = column('T24, the next half hour', 'forecast');
const measured = column('T24, the next half hour', 'measured');
expect(forecast.length - measured.filter(mw => mw !== null).length > 25, 'the forecast does not reach half an hour ahead');
expect(answers.get('Energy lost, last 24 hours').columns.every(lost => lost.values[0] > 1), 'no energy was lost');
// the view must give the output that the readings give; the first and last buckets differ, as the farm wrote in between
const outputs = title => new Map(answers.get(title).columns[0].values.map((time, i) => [time, column(title, 'output')[i]]));
const raw = outputs('Output and wind');
const shared = [...outputs('Output and wind, from the view farm_minute')].filter(([time]) => raw.has(time)).slice(2, -2);
expect(shared.length > 100, 'the view farm_minute has only ' + shared.length + ' buckets of the readings');
expect(shared.every(([time, output]) => Math.abs(output - raw.get(time)) < 1e-6), 'the view farm_minute differs from the readings');
const codes = answers.get('What the turbines say').columns.find(column => column.name === 'code').values;
expect(['GEARBOX_HOT', 'TRIPPED', 'RESTARTED', 'FIRMWARE'].every(code => codes.includes(code)), 'an event is missing: ' + codes);

await new Promise(resolve => setTimeout(resolve, 5_000));
const later = (await ask(dashboard.panels.find(panel => panel.title === 'Readings stored'))).first;
expect(later >= stored + 3 * 24, 'the farm is not live: ' + stored + ' readings, then ' + later);
console.log('every panel answers, and the farm is live');
