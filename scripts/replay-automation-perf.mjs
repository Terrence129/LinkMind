// Two backend builds, one browser and fixture protocol. See docs/agent/automation-performance.md.
import assert from 'node:assert/strict';
import {execFile, execFileSync, spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdir, writeFile} from 'node:fs/promises';
import {availableParallelism, loadavg} from 'node:os';
import {createInterface} from 'node:readline';
import {setTimeout as sleep} from 'node:timers/promises';
import {promisify} from 'node:util';

const env = process.env;
const schema = env.LINKMIND_PERF_SCHEMA;
const native = env.LINKMIND_PERF_NATIVE === '1';
assert.equal(process.argv[2], '--delivery');
assert.match(schema ?? '', /^perf[a-z0-9_]{8,42}$/);
assert.equal(env.LINKMIND_DB_PORT, native ? '58761' : '58438');
assert.equal(env.LINKMIND_DB_USER, 'lm_automation');
assert.equal(env.PGOPTIONS, '-c search_path=' + schema);
assert.equal(env.SPRING_DATASOURCE_URL, 'jdbc:postgresql://127.0.0.1:' + env.LINKMIND_DB_PORT + '/linkmind_demo?currentSchema=' + schema +
    '&ApplicationName=' + schema);
assert.equal(env.LINKMIND_REPLAY_WEB, 'http://127.0.0.1:' + (native ? '58762' : '56144'));
assert.equal(env.LINKMIND_REPLAY_BACKEND_PORT, native ? '58763' : '58144');
assert.equal(env.LINKMIND_REPLAY_FIXTURE, 'http://127.0.0.1:' + (native ? '58764' : '59144'));
assert.equal(env.LINKMIND_MODEL_URL, env.LINKMIND_REPLAY_FIXTURE + '/v1/responses');
assert.equal(env.LINKMIND_REPLAY_ONLY_MODEL, 'OpenAI');
assert.match(env.LINKMIND_REPLAY_NAMESPACE ?? '', /^[a-f0-9-]{36}$/);
const waves = native ? 2 : 4, fixed = 6, dynamic = 8, tabs = 5, delaySeconds = 2.5;
const total = waves * (fixed + dynamic);
const idleMs = 10_000;
const round = n => Math.round(n * 10) / 10;
function metric(data) {
    assert(data.length && data.every(Number.isFinite));
    const sorted = [...data].sort((a,b) => a - b);
    const at = q => round(sorted[Math.ceil(q * sorted.length) - 1]);
    return {n: data.length, p50: at(.5), p95: at(.95), max: at(1)};
}

function javaSample() {
    const stdout = execFileSync('ps', ['-p', env.LINKMIND_REPLAY_BACKEND_PID, '-o', 'time=,rss='], {encoding: 'utf8'});
    const [time, kib] = stdout.trim().split(/\s+/);
    const cpuSeconds = time.split(':').reduce((sum, part) => sum * 60 + Number(part), 0);
    assert(Number.isFinite(cpuSeconds) && Number(kib) > 0);
    return {cpuSeconds, rssMiB: Number(kib)/1024, time: performance.now(), load: loadavg()[0]};
}

// Scoped table counters exclude other agents. Database transaction totals can include other clients.
function counters(sql) {
    return JSON.parse(sql("SELECT json_build_object('scans',(SELECT COALESCE(sum(seq_scan + idx_scan),0) " +
        "FROM pg_stat_user_tables WHERE schemaname=current_schema()), 'transactions',xact_commit+xact_rollback) " +
        "FROM pg_stat_database WHERE datname=current_database()"));
}

// Sample this backend only. Leave statement text, parameters, other clients and blocker identities in PostgreSQL.
async function traceContention(fn) {
    const labels = ['work_inputs_current', 'work_sources_current', 'work_authorized', 'work_visible',
        'work_schedule', 'work_alarm', 'delegated_work', 'conversation_model_call', 'conversation_message',
        'conversation_turn', 'conversation', 'channel_current_work_destination', 'work_channel_current'];
    const query = `WITH clients AS MATERIALIZED (
        SELECT * FROM pg_stat_activity WHERE datname=current_database() AND application_name='${schema}'
    ) SELECT json_build_object('at', statement_timestamp(), 'connections', count(*), 'active',
        count(*) FILTER (WHERE state='active'), 'rows', json_agg(json_build_object('at', clock_timestamp(), 'ageMs',
            round(1000 * EXTRACT(epoch FROM clock_timestamp() - query_start)),
            'wait', wait_event_type, 'event', wait_event, 'blockers', cardinality(pg_blocking_pids(pid)),
            'labels', ARRAY(SELECT name FROM unnest(ARRAY[${labels.map(value => "'" + value + "'").join(',')}])
                AS name WHERE position(name IN lower(query)) > 0))) FILTER (WHERE state='active')) FROM clients`;
    const child = spawn('psql', ['-X', '-w', '-qAt', '-h', '127.0.0.1', '-p', env.LINKMIND_DB_PORT, '-U', 'lm_automation',
        '-d', 'linkmind_demo', '-v', 'ON_ERROR_STOP=1'],
        {stdio:['pipe','pipe','inherit'], env:{...env, PGPASSWORD:env.LINKMIND_DB_PASSWORD ?? '', PSQL_WATCH_PAGER:''}});
    child.stdin.end(query + '\n\\watch 0.2\n');
    const closed = once(child, 'close');
    let output = '';
    child.stdout.setEncoding('utf8').on('data', part => { output += part; });
    try { return await fn(); }
    finally {
        child.kill('SIGTERM');
        await closed;
        const ticks = output.split('\n').filter(line => line.startsWith('{') && line.endsWith('}')).map(line => JSON.parse(line));
        const records = ticks.flatMap(t => t.rows ?? []);
        await writeFile(env.LINKMIND_REPLAY_ARTIFACTS + '/automation-connections.json',
            JSON.stringify(ticks.map(({at, connections, active}) => ({at, connections, active}))));
        await writeFile(env.LINKMIND_REPLAY_ARTIFACTS + '/automation-waits.json', JSON.stringify(records));
        console.log('Active backend samples', records.length, 'blocked', records.filter(row => row.blockers > 0).length);
    }
}

async function measured(sql, fn) {
    const before = counters(sql), start = javaSample();
    const rss = [start.rssMiB];
    const timer = setInterval(() => rss.push(javaSample().rssMiB), 500);
    try {
        const data = await fn();
        const finish = javaSample(), after = counters(sql);
        rss.push(finish.rssMiB);
        const elapsed = (finish.time - start.time) / 1000;
        return {seconds: round(elapsed), hostLoad1m:[round(start.load), round(finish.load)],
            cpuPercentOfOneCore: round(100*(finish.cpuSeconds - start.cpuSeconds)/elapsed),
            rssMiB: metric(rss), tableScansPerSecond: round((after.scans - before.scans)/elapsed),
            databaseTransactionsPerSecond: round((after.transactions - before.transactions)/elapsed), data};
    } finally { clearInterval(timer); }
}

// Collect aggregate counters only. Attach exclusively to the JVM started by the same replay shell.
async function memoryProbe(pid) {
    assert.equal(+execFileSync('ps', ['-p', pid, '-o', 'ppid=']), process.ppid);
    const command = async (...args) => (await promisify(execFile)(env.JAVA_HOME + '/bin/jcmd', [pid, ...args],
        {timeout:15_000})).stdout;
    const flags = await command('VM.flags');
    for (const expected of ['InitialHeapSize=536870912', 'MaxHeapSize=536870912', '+UseG1GC']) {
        assert(flags.split(/\s+/).includes('-XX:' + expected), 'Expected JVM flag ' + expected);
    }
    const version = (await command('VM.version')).split('\n').slice(1).join('\n').trim();
    const snapshots = [];
    return async (phase) => {
        if (phase === 'postGC') assert.match(await command('GC.run'), /Command executed successfully/);
        const heap = await command('GC.heap_info');
        const used = heap.match(/garbage-first heap\s+total [^\n]*?used (\d+)K/);
        assert(used, 'Expected G1 heap usage');
        const nmt = await command('VM.native_memory', 'summary', 'scale=KB');
        const committedKiB = {};
        for (const [,name,size] of nmt.matchAll(/^\s*-\s+(.+?)\s+\(reserved=\d+KB, committed=(\d+)KB/gm)) {
            committedKiB[name] = +size;
        }
        const total = +nmt.match(/Total: reserved=\d+KB, committed=(\d+)KB/)?.[1];
        const threads = +nmt.match(/\(threads? #(\d+)\)/)?.[1];
        assert(total > committedKiB['Java Heap'] && threads > 0, 'Enable -XX:NativeMemoryTracking=summary');
        snapshots.push({phase, rssMiB:round(javaSample().rssMiB), usedMiB:round(+used[1]/1024), threads,
            nativeCommittedMiB:round((total-committedKiB['Java Heap'])/1024), committedKiB});
        await writeFile(env.LINKMIND_REPLAY_ARTIFACTS + '/automation-native.json',
            JSON.stringify({version, snapshots}, null, 2));
    };
}

// The optional native profile requests a single GC after all timed stages and closed tabs.
export async function benchmark(page, model, tag, helpers) {
    if (!native && env.LINKMIND_PERF_HEAP !== '1') return run(page, model, tag, helpers);
    const pid = env.LINKMIND_REPLAY_BACKEND_PID;
    assert.match(pid, /^[1-9][0-9]+$/);
    await mkdir(env.LINKMIND_REPLAY_ARTIFACTS, {recursive:true});
    const snapshot = native ? await memoryProbe(pid) : null;
    await snapshot?.('startup');
    const sampler = spawn(env.JAVA_HOME + '/bin/jstat', ['-gc', '-t', pid, native ? '500' : '2000'], {stdio:['ignore','pipe','inherit']});
    const closed = once(sampler, 'close').catch(error => console.warn('jstat unavailable', error.code));
    let phase = 'setup', names;
    const samples = [];
    createInterface({input:sampler.stdout}).on('line', line => {
        const columns = line.trim().split(/\s+/);
        if (columns.includes('YGC')) names = columns;
        else if (names && columns.length === names.length && Number.isFinite(+columns[0])) {
            const fields = Object.fromEntries(names.map((name, index) => [name, Number(columns[index])]));
            const mib = key => round(['S0','S1','E','O'].reduce((sum, group) => sum + fields[group+key], 0) / 1024);
            samples.push({phase, rssMiB:round(javaSample().rssMiB), capacityMiB:mib('C'), usedMiB:mib('U'), fields});
        }
    });
    try {
        await run(page, model, tag, helpers, name => { phase = name; }, snapshot);
        phase = 'afterClose';
        await sleep(native ? 10_000 : 30_000);
        if (native) {
            await snapshot('afterClose');
            phase = 'postGC';
            await snapshot(phase);
            await sleep(600);
            assert(samples.some(s => s.phase === phase && s.fields.FGC > 0), 'Expected full GC counter');
        }
    } finally {
        sampler.kill('SIGTERM');
        await closed;
        await mkdir(env.LINKMIND_REPLAY_ARTIFACTS, {recursive:true});
        await writeFile(env.LINKMIND_REPLAY_ARTIFACTS + '/automation-heap.json', JSON.stringify(samples));
        console.log('HotSpot samples for the replay process', samples.length);
    }
}

async function run(page, model, tag, {
    main, createChat, sendComplete, send, control, done, works, sql, waitFor, match, text, tool, freshPage,
}, phase = () => {}, snapshot = null) {
    assert.equal(sql('SELECT current_schema()'), schema);
    const chat = await main(page, model);
    assert.equal(sql('SELECT count(*) FROM work_schedule'), '0');
    const time = new Date(Date.now() + 8 * 3600000).toISOString().slice(11,16);
    const batches = [];
    const plan = actions => control({action:'plan', model:model.model, actions});
    for (let group=0; group<waves; group++) {
        const jobs = [];
        for (let i=0; i<dynamic+fixed; i++) {
            const name = 'perf-' + tag + '-' + group + '-' + i;
            const fixedText = i < fixed ? '固定 ' + name : null;
            const goal = fixedText ? '提醒我「' + fixedText + '」' : '整理合成材料 ' + name + '，在本会话报告结果';
            const input = {title: name, goal, days:[1,2,3,4,5,6,7], time, zone:'UTC', fixedText};
            await plan(tool(model, 'accept_recurring_work', input));
            await plan(text(model, '已安排 ' + name));
            const {view} = await sendComplete(page, '每天 UTC ' + time + ' ' + goal);
            assert(view.tools.some(t => t.tool === 'accept_recurring_work' && t.state === 'SUCCEEDED'),
                JSON.stringify(view.tools.map(t => [t.tool, t.state, t.reason])));
            jobs.push(name);
        }
        batches.push(jobs);
        console.log('Created via composer', batches.length * (fixed + dynamic), '/', total);
    }
    const assignments = await works(page, chat);
    assert.equal(assignments.length, total);
    assert(assignments.every(job => job.state === 'WAITING' && job.schedule.nextAt));
    assert.equal(Number(sql('SELECT count(*) FROM work_schedule WHERE fixed_text IS NOT NULL')), fixed * waves);
    await page.close();
    await sleep(2000);
    phase('idle');
    const idle = await measured(sql, () => sleep(idleMs));
    console.log('Backend idle without open tabs', JSON.stringify(idle));
    await snapshot?.('idle');

    // One real composer per independent chat, with identical prompts and concurrency in both conditions.
    phase('warmup');
    const pages = [];
    for (let i=0; i<tabs; i++) {
        const p = await freshPage();
        await createChat(p, model);
        pages.push(p);
    }
    let chatIndex = 0;
    async function foreground() {
        const request = ++chatIndex;
        const msgs = pages.map((_, index) => '提问-' + request + '-' + index + '-' + tag);
        const answers = msgs.map(value => '收到-' + value);
        for (let i=0; i<tabs; i++) await match(model, [msgs[i]], text(model, answers[i]), ['You are the worker']);
        return Promise.all(pages.map(async (p, i) => {
            // Frame-ready DOM time inside the page excludes Playwright retries and click preparation.
            // The empty composer offers voice input. Typing exposes the submit button.
            await p.getByLabel('消息', {exact:true}).fill(msgs[i]);
            const submit = p.getByRole('button', {name:'发送', exact:true});
            await submit.evaluate((node, answer) => {
                node.addEventListener('click', () => {
                    const start = performance.now();
                    window.perfVisible = null;
                    const observe = () => {
                        const shown = Array.from(document.querySelectorAll('.message.assistant')).some(el =>
                            el.textContent.includes(answer) && el.getClientRects().length && getComputedStyle(el).visibility === 'visible');
                        if (shown) window.perfVisible = performance.now() - start;
                        else if (performance.now() - start < 15000) requestAnimationFrame(observe);
                    };
                    requestAnimationFrame(observe);
                }, {capture:true, once:true});
            }, answers[i]);
            const sent = await send(p, msgs[i]);
            await p.waitForFunction(() => window.perfVisible != null, undefined, {timeout:16000});
            const duration = await p.evaluate(() => window.perfVisible);
            await done(p, sent.reply.turnId);
            return duration;
        }));
    }
    await foreground();
    phase('foreground');
    const foregroundOnly = await measured(sql, async () => {
        const samples = [];
        for (let i=0; i<waves; i++) samples.push(...await foreground());
        return samples;
    });
    console.log('Chat alone', JSON.stringify(metric(foregroundOnly.data)));
    await snapshot?.('foreground');

    const active = () => Number(sql("SELECT count(*) FROM conversation_model_call c JOIN conversation_turn t ON t.id=c.turn_id WHERE t.entry='WORKER' AND c.finished_at IS NULL"));
    const delivered = () => Number(sql("SELECT count(*) FROM delegated_work_message WHERE kind='RESULT'"));
    const atSubmit = [];
    phase('underLoad');
    await mkdir(env.LINKMIND_REPLAY_ARTIFACTS, {recursive:true});
    const underLoad = await traceContention(() => measured(sql, async () => {
        const samples = [];
        for (const jobs of batches) {
            const group = atSubmit.length + 1;
            const ids = jobs.map(name => {
                const id = assignments.find(job => job.title === name)?.id;
                assert.match(id ?? '', /^[a-f0-9-]{36}$/);
                return "'" + id + "'";
            });
            for (const name of jobs.slice(fixed)) {
                await match(model, ['You are the worker', name],
                    [{delay:delaySeconds}, ...tool(model, 'report_work', {text:'动态 ' + name})]);
            }
            // Compress only first due times, once per assignment. All other writes go through normal code paths.
            assert.equal(sql("UPDATE work_schedule SET next_at=statement_timestamp()+interval '500 milliseconds' WHERE work_id IN (" +
                ids.join(',') + ')'), 'UPDATE ' + jobs.length);
            await waitFor(() => active() >= 2, 'Expected concurrent worker requests');
            await sleep(300);
            atSubmit.push(active());
            samples.push(...await foreground());
            await waitFor(() => delivered() === group * jobs.length, 'Expected all Web deliveries in the wave');
            console.log('Wave', group, 'active', atSubmit.at(-1), 'visible ms', samples.slice(-tabs).map(round));
        }
        return samples;
    }));
    await snapshot?.('underLoad');
    const rows = JSON.parse(sql("SELECT json_agg(a) FROM (" +
        "SELECT (s.fixed_text IS NOT NULL) AS fixed, r.outcome, " +
        "EXTRACT(epoch FROM r.recorded_at-r.scheduled_for)*1000 AS recorded, " +
        "EXTRACT(epoch FROM c.started_at-r.scheduled_for)*1000 AS started, " +
        "EXTRACT(epoch FROM m.created_at-r.scheduled_for)*1000 AS delivered " +
        "FROM work_schedule_run r JOIN work_schedule s USING(work_id) JOIN delegated_work w ON w.id=s.work_id " +
        "LEFT JOIN delegated_work_message m ON m.work_id=w.id AND m.kind='RESULT' " +
        "LEFT JOIN delegated_work_input i ON i.work_id=w.id AND i.source='schedule' " +
        "LEFT JOIN conversation_model_call c ON c.turn_id=i.turn_id) a"));
    assert.equal(rows.length, total);
    assert(rows.every(row => row.outcome === 'TRIGGERED' && row.delivered != null));
    const due = fixedType => rows.filter(row => row.fixed === fixedType);
    const totals = JSON.parse(sql("SELECT json_build_object(" +
        "'webDeliveries',(SELECT count(*) FROM delegated_work_message WHERE kind='RESULT')," +
        "'distinctJobs',(SELECT count(DISTINCT work_id) FROM delegated_work_message WHERE kind='RESULT')," +
        "'notices',(SELECT count(*) FROM conversation_notice)," +
        "'messages',(SELECT count(*) FROM conversation_message)," +
        "'workerCalls',(SELECT count(*) FROM conversation_model_call m JOIN conversation_turn t ON t.id=m.turn_id WHERE t.entry='WORKER')," +
        "'modelCalls',(SELECT count(*) FROM conversation_model_call))"));
    assert.equal(totals.workerCalls, dynamic * waves);
    assert.equal(totals.distinctJobs, total);
    assert.equal(totals.webDeliveries, total);
    assert.equal(totals.notices, 0);
    assert(due(true).every(row => row.started === null));
    const concurrentAtInsert = JSON.parse(sql(`SELECT json_agg(concurrency ORDER BY created_at) FROM (
        SELECT a.created_at, (SELECT count(*) FROM conversation_model_call m JOIN conversation_turn w ON w.id=m.turn_id
            WHERE w.entry='WORKER' AND m.started_at<=a.created_at AND m.finished_at>a.created_at) AS concurrency
        FROM conversation_turn a WHERE a.entry='CHAT' ORDER BY a.created_at DESC,a.id LIMIT ${waves*tabs}) q`));
    const summary = {schema, cores: availableParallelism(), waves, tabs, fixed, dynamic, delaySeconds, totals,
        idle, atSubmit, concurrentAtInsert,
        foregroundOnly: {...foregroundOnly, data:metric(foregroundOnly.data)},
        underLoad: {...underLoad, data:metric(underLoad.data)},
        dueToRecordFixed:metric(due(true).map(row=>row.recorded)),
        dueToRecordDynamic:metric(due(false).map(row=>row.recorded)),
        dueToFirstModelCall:metric(due(false).map(row=>row.started)),
        dueToWebFixed:metric(due(true).map(row=>row.delivered)),
        dueToWebDynamic:metric(due(false).map(row=>row.delivered))};
    await writeFile(env.LINKMIND_REPLAY_ARTIFACTS + '/automation-perf.json', JSON.stringify({
        summary, rows, foregroundOnly: foregroundOnly.data, underLoad: underLoad.data,
    }, null, 2));
    console.log('PERF', JSON.stringify(summary));
    await Promise.all(pages.map(p=>p.context().close()));
}
