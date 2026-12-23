// Build the backend jar first. This replay uses a fresh schema in linkmind_demo and a loopback model.
import assert from 'node:assert/strict';
import {execFileSync, spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {copyFile, mkdtemp, rename, unlink} from 'node:fs/promises';
import {createWriteStream} from 'node:fs';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';

const liveProvider=process.argv[2];
if (liveProvider && !['OpenAI','DeepSeek'].includes(liveProvider)) throw Error('Choose OpenAI or DeepSeek');
const builtJar = process.env.LINKMIND_REPLAY_JAR ?? fileURLToPath(new URL('../backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar', import.meta.url));
const schema = 'dream_replay_' + randomUUID().replaceAll('-', '');
const dbPort = process.env.LINKMIND_DB_PORT ?? '5432';
const dbUser = process.env.LINKMIND_DB_USER ?? process.env.USER;
const dir = await mkdtemp(path.join(tmpdir(), 'linkmind-dream-'));
const jar = path.join(dir, 'backend.jar');
await copyFile(builtJar, jar);
const logPath = path.join(dir, 'backend.log');
const log = createWriteStream(logPath);
const sql = query => execFileSync('psql', ['-XAtw', '-v', 'ON_ERROR_STOP=1', '-h', '127.0.0.1',
    '-p', dbPort, '-U', dbUser, '-d', 'linkmind_demo', '-c', query], {
    encoding: 'utf8', env: {...process.env, PGOPTIONS: '-c client_min_messages=warning -c search_path='+schema, PGPASSWORD: process.env.LINKMIND_DB_PASSWORD ?? ''}
}).trim();

const learned = '我习惯在山间小屋的西侧房间读书。';
const revoked = '我在展厅门口等旧相机修好。';
const longHead = '整理资料页首';
const crowdedText='我协调事项，容量核查：'+Array.from({length:75},(_,i)=>'角色'+(i+1)).join('、');
const longTail = '最后一条是周一取样';
const longSource = longHead + '资料'.repeat(2600) + longTail;
let releaseLong;
const longGate = new Promise(resolve => {releaseLong=resolve;});
let longTailReads=0;
const groupInputs=[];
const readerInputs=[];
const groupConsent='允许时效回放群临时查看我习惯的阅读场所。';
const fixtureCalls=new Map();
const plannedSelection=new Map();
const firstMeeting='读一下你自己的头像。';
const introduction='这是我家养的狗，名字叫多福。';
const dog='多福是主人家养的狗。';
const meeting='主人告诉我，微信头像里的小狗是多福。';
const described='下次交接请找白帆站的夜班站长。';
const identified='我是前面说的白帆站的夜班站长，交接单由我签。';
const dailyPreferences=['我喜欢用浅灰色纸写索引。','我喜欢用藏蓝色线装订。'];
const retryPreferences=['排练前我通常先校音。','打样时我喜欢先做缩印。','制版时我习惯用红笔标页码。'];
let releaseCoverage;
const coverageGate=new Promise(resolve=>{releaseCoverage=resolve;});
let failedReviewCount=0;
const reviewPages=new Map();
const retainedDesign='新版胸针沿用这个图案。';
const originalDesign='首枚胸针的图案是绯羽。';
const derivedDesign='新版胸针的图案是绯羽。';
let derivedContext;
const latePrivateReviews=new Map();
const repair='工位临时改用青榆接头。';
const warranty='独立保修号是灰雀。';
let releaseRepair;
const repairGate=new Promise(resolve=>{releaseRepair=resolve;});
const neutral = '帮我润色一下这句话。';
const interrupted = '每周我都留出时间练习陶艺。';
let releaseInterrupted;
const interruptedGate = new Promise(resolve => { releaseInterrupted = resolve; });
let release;
const gate = new Promise(resolve => { release = resolve; });
const reviews = [];
const socialReceipts = [];
const ownRole = '我负责联络场地';
const initialRole = '我负责联络场地，阿宁负责统计人数，老周负责审批。';
const observedThirdParty = '我来统计人数。';
const premise='松湾巡演的演出在东区。', transport='松湾巡演的接驳车应开往演出所在区。';
const conclusion='松湾巡演的接驳车应开往东区。', relocated='松湾巡演的演出改在西区，接驳车也要跟随演出地点。';
const revisedTransport='松湾巡演的接驳车应开往西区。';
const contradictoryRole='阿宁负责联系参展者。';
const handoff = '我接过联络任务，从今天起由我联系场地。';
const rumor = '听说另外的人可能要接手了。';
const query = '问一下我们之前的场地联络记录。';
const introductions=['我上次把阿宁介绍给了大家。','我负责预约工作室。'];
const model = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const request = JSON.parse(Buffer.concat(chunks));
    let content = '好。';
    const last = request.messages.at(-1).content;
    const groupRequest=request.messages.some(m=>m.role==='system' && m.content.includes('answering the current member in this group'));
    if (groupRequest) groupInputs.push(request);
    const activeQuestion=request.messages.findLast(m=>m.role==='user')?.content;
    const selection=request.messages.at(-1).role==='tool' && plannedSelection.get(activeQuestion);
    const revision=selection ? JSON.parse(last).receipt?.revisions?.[0] : null;
    if (fixtureCalls.has(last) || revision || (groupRequest && request.tools?.length && request.messages.at(-1).role!=='tool')) {
        const name=revision?'reply_with_source_passage':groupRequest?'group_memory_search':fixtureCalls.get(last).name;
        const args=revision?{itemId:revision.itemId,revision:revision.revision,sourceId:revision.sourceId,asOf:'2003-01-01',before:'',after:'',...selection}:groupRequest?{query:''}:fixtureCalls.get(last).args;
        res.writeHead(200,{'content-type':'text/event-stream'});
        res.end('data: '+JSON.stringify({choices:[{delta:{tool_calls:[{index:0,id:'call-'+randomUUID(),type:'function',
            function:{name,arguments:JSON.stringify(args)}}]},finish_reason:'tool_calls'}]})+'\n\ndata: [DONE]\n\n');
        return;
    }
    if(request.messages.some(m=>m.role==='system' && m.content.startsWith('Write a concise reader-facing message'))) {
        readerInputs.push(request);
        content=JSON.parse(last).join('。');
    } else if (groupRequest) {
        content=JSON.parse(request.messages.findLast(m=>m.role==='tool')?.content??'[]').join('、') || '没有可用的群共享事实。';
    } else if (request.messages.at(-1).role === 'tool') {
        socialReceipts.push(JSON.parse(last).receipt);
    } else if (last === query) {
        res.writeHead(200, {'content-type': 'text/event-stream'});
        res.end('data: ' + JSON.stringify({choices: [{delta: {tool_calls: [{index: 0, id: 'call-' + randomUUID(),
            type: 'function', function: {name: 'memory_search', arguments: JSON.stringify({query: '青松项目'})}}]},
            finish_reason: 'tool_calls'}]}) + '\n\ndata: [DONE]\n\n');
        return;
    } else if (request.messages[0]?.content?.includes('Independently check each proposed memory')) {
        const rows=JSON.parse(last);
        content=JSON.stringify({checks:rows.map(row=>({id:row.id,supported:true,
            parts:[{detail:row.statement,quote:row.quotes[0]}]}))});
    } else if (request.messages[0]?.content?.startsWith('Organize these memory records')) {
        const rows=JSON.parse(last);
        const organize=input=>{
            const workshop=s=>introductions.some(i=>s.includes(i)) || s==='阿宁经引荐后负责预约工作室。';
            const matches=workshop(input.source) ? workshop : text=>text.includes('多福') && input.source.includes('多福');
            const sameTopic=(input.members??[]).filter(m=>matches(m.statement)).map(m=>m.itemId);
            const pet=input.source.includes('多福');
            const entities=pet?[{kinds:input.source===meeting?['animal','dog']:['pet'],name:'多福',role:'宠物'},{self:'owner',role:'主人'},
                ...(input.source===meeting?[{self:'assistant',role:'头像使用者'}]:[])]:[];
            if(pet) entities[0].id=input.anchors.find(x=>x.label==='多福')?.id ?? 'new';
            if (input.source.endsWith(described)) entities.push({name:'白帆站的夜班站长',id:'new',role:'交接'});
            const speakerEntity=input.source.endsWith(identified) ? input.anchors?.find(a=>a.label==='白帆站的夜班站长')?.id : undefined;
            return {duplicateOf:null,sameTopic,entities,speakerEntity,speakerQuote:speakerEntity ? identified : undefined,experience:input.source===meeting?meeting:null,topic:workshop(input.source)?'工作室预约':input.source.includes('多福')?'多福':'Notes',cues:'',prominence:workshop(input.source)?2:0};
        };
        content=JSON.stringify(rows.source ? organize(rows) :
            Object.fromEntries(Object.entries(rows).filter(([key])=>key!=='shared').map(([key,row])=>[key,{...organize({...rows.shared,...row}),sameEpisode:key==='b0'?null:'b0'}])));
    } else if (last.startsWith('{') && JSON.parse(last).sources) {
        const input = JSON.parse(last);
        reviews.push(input);
        const source = input.sources.find(s => [learned, revoked, interrupted].includes(s.quote));
        if (source?.quote === revoked) await gate;
        if (source?.quote === interrupted && reviews.filter(r => r.sources.some(s => s.quote === interrupted)).length === 1) {
            await interruptedGate;
        }
        let proposals = source ? [{statement: source.quote,evidence:[source.ref]}] : [];
        const stage=input.existingMemories.find(m=>m.statement===premise);
        const bus=input.existingMemories.find(m=>m.statement===conclusion && m.superseded);
        const first=input.sources[0];
        if (first.quote===introduction) {
            proposals=[{statement:dog,evidence:[first.ref]}];
            const previous=input.surroundingSources.find(s=>s.quote===firstMeeting);
            if (previous?.observation?.application==='微信') {
                assert.deepEqual(previous.observation,{application:'微信',kind:'avatar',viewer:'assistant',accountHolder:'assistant'});
                proposals.push({statement:meeting,evidence:[first.ref,previous.ref]});
            }
        }
        if (first.quote===transport && stage)
            proposals=[{statement:conclusion,evidence:[first.ref,stage.ref]}];
        if (first.quote===relocated) {
            if (bus) {
                const revised=input.existingMemories.find(m=>m.statement===relocated);
                proposals=[{memory:bus.ref,statement:revisedTransport,evidence:[first.ref,revised.ref]},
                    {statement:'无关的新笔记',evidence:[first.ref]}];
            } else if (stage) proposals=[{memory:stage.ref,statement:relocated,evidence:[first.ref]}];
        }
        const coverage=input.sources.find(s=>dailyPreferences.includes(s.quote)||retryPreferences.includes(s.quote));
        if (coverage) {
            if (coverage.quote===retryPreferences[0]) await coverageGate;
            if (coverage.quote===retryPreferences[1] && failedReviewCount++===0) {
                res.writeHead(503,{'content-type':'application/json'});
                res.end(JSON.stringify({error:'controlled review failure'}));
                return;
            }
            proposals=[{statement:coverage.quote,evidence:[coverage.ref]}];
        }
        if(source?.quote===learned) proposals[0].fields={场所:"山间小屋"};
        for (const [primary,scenario] of reviewPages) {
            const origin=input.sources.find(s=>s.quote===primary);
            if (origin) {
                scenario.pages.push(input.sources.map(s=>s.quote));
                proposals.push({statement:scenario.claim,evidence:[origin.ref,input.sources.find(s=>s.quote===scenario.cited).ref]});
            }
            const independent=input.sources.find(s=>s.quote===scenario.independent);
            if (independent) proposals.push({operation:'save',evidence:[independent.ref],statement:independent.quote});
        }
        const retained=input.sources.find(s=>s.quote===retainedDesign);
        if (retained) {
            derivedContext=input.existingMemories.find(m=>m.statement===originalDesign);
            if (derivedContext) proposals=[{operation:'save',statement:derivedDesign,evidence:[retained.ref]}];
        }
        const repairSource=input.sources.find(s=>s.quote===repair);
        if (repairSource) {
            await repairGate;
            proposals=[{operation:'save',statement:repair,evidence:[repairSource.ref]}];
        }
        const lateSource=input.sources.find(s=>latePrivateReviews.has(s.quote));
        if (lateSource) {
            const scenario=latePrivateReviews.get(lateSource.quote);
            const old=input.existingMemories.find(m=>m.statement.startsWith(scenario.subject));
            scenario.snapshots.push(old?.statement);
            if (scenario.snapshots.length===1) {
                proposals=[{operation:scenario.operation,statement:scenario.stale,evidence:[lateSource.ref],...(scenario.operation==='revise'?{memory:old.ref}:{})}];
                await scenario.gate;
            } else {
                proposals=[];
            }
        }
        const longPart=input.sources.find(s=>s.quote.includes(longHead)||s.quote.includes(longTail));
        if (longPart?.quote.includes(longTail)) {
            if (++longTailReads===1) await longGate;
            proposals=[{operation:'save',statement:longTail,evidence:[{ref:longPart.ref,quote:longTail}]}];
        }
        if (input.collaboration?.actorId && !(input.sources.length===1 && introductions.includes(input.sources[0].quote))) {
            assert.ok(input.existingMemories.every(m => m.statement !== learned));
            const observed = input.sources[0];
            const current = input.existingMemories.find(m => m.statement.endsWith(ownRole));
            const revise = current && observed.quote === handoff;
            proposals = [{operation: revise ? 'revise' : 'save', evidence:[observed.ref],
                basis: observed.quote === rumor ? 'reported' : 'direct',
                statement: input.collaboration.speaker + '：' + observed.quote,
                ...(observed.quote === initialRole ? {participants: [
                    {role:'场地联络', mention:'我', actorId:input.collaboration.actorId},
                    {role:'统计人数', mention:'阿宁', actorId:input.verifiedActors.find(a=>a.name==='阿宁').actorId, basis:'direct'},
                    {role:'审批', mention:'老周', basis:'direct'},
                ]} : {}),
                ...(revise ? {memory:current.ref} : {})}];
            if (introductions.includes(observed.quote)) {
                const [intro,other]=introductions.map(text=>input.sources.find(s=>s.quote===text));
                assert.ok(intro && other);
                assert.notEqual(intro.actorId,other.actorId);
                const direct=s=>({evidence:[s.ref],statement:s.speaker+'：'+s.quote,basis:'direct'});
                proposals=[
                    {...direct(intro),participants:[{role:'被介绍人',mention:'阿宁',actorId:other.actorId},
                        {role:'引荐人',mention:intro.speaker,actorId:intro.actorId}]},
                    direct(other),
                    {...direct(intro),basis:'observed',statement:'阿宁经引荐后负责预约工作室。',
                        evidence:[intro.ref,other.ref]},
                    {...direct(intro),evidence:[intro.ref,'m999'],statement:'引用不存在的证据'},
                ];
            }
            if (observed.quote === observedThirdParty) proposals=[{statement:observed.quote,evidence:[observed.ref]}];
            if (observed.quote === initialRole) {
                proposals.push({operation:'save',basis:'direct',evidence:[{ref:observed.ref,quote:ownRole}],
                    statement:input.collaboration.speaker+'：'+ownRole});
            }
            if (observed.quote === contradictoryRole) {
                proposals[0].participants=[{role:'联系人',mention:'阿宁',actorId:input.collaboration.actorId}];
            }
            if (observed.quote === crowdedText) {
                const named=input.verifiedActors.find(a=>a.name.startsWith('角色'));
                proposals[0].participants=[{role:'协调',mention:'我',actorId:input.collaboration.actorId},
                    {role:'出席',mention:named.name,actorId:named.actorId,basis:'direct'}];
            }
        }
        if (first.quote==='收到，晚安。') proposals=[];
        if (first.quote==='我的邮件账号是 bridge-2025') proposals[0].otherAccount='bridge-2025';
        if (first.quote==='我的微信账号是 bridge-2024' || first.quote==='我的微信账号是 bridge-20240')
            proposals[0].otherAccount='bridge-2024';
        if (first.quote==='禾舟和海棠是同一个人' || first.quote==='重新确认过，海棠和禾舟确实是同一个人') proposals=[{statement:first.quote,evidence:[first.ref],
            identity:{first:'禾舟',second:'海棠',same:true}}];
        if (first.quote==='说错了禾舟和海棠是两个不同的人') proposals=[{statement:first.quote,evidence:[first.ref],
            identity:{first:'禾舟',second:'海棠',same:false}}];
        content = JSON.stringify({proposals});
    }
    res.writeHead(200, {'content-type': 'text/event-stream'});
    res.end('data: ' + JSON.stringify({choices: [{delta: {content}, finish_reason: 'stop'}],usage:{prompt_tokens:15,completion_tokens:8,total_tokens:23}})
        + '\n\ndata: [DONE]\n\n');
});
await new Promise(resolve => model.listen(0, '127.0.0.1', resolve));
const modelPort = model.address().port;
const portProbe = createServer();
await new Promise(resolve => portProbe.listen(0, '127.0.0.1', resolve));
const port = portProbe.address().port;
await new Promise(resolve => portProbe.close(resolve));
const base = 'http://127.0.0.1:' + port;
const password = randomUUID();
const passwordB = randomUUID();
let processHandle, ownsSchema = false, cookie;
async function until(condition, label) {
    const deadline = Date.now() + (liveProvider ? 180_000 : 30_000);
    while (Date.now() < deadline) {
        if (processHandle && (processHandle.exitCode !== null || processHandle.signalCode !== null)) throw Error('Backend exited. See ' + logPath);
        if (await condition()) return;
        await delay(150);
    }
    throw Error('Timed out waiting for ' + label + '. See ' + logPath);
}
async function post(route, data) {
    const r = await fetch(base + '/api/' + route, {method: 'POST', headers: {
        'content-type': 'application/json', origin: base, ...(cookie ? {cookie} : {})},
        body: data === undefined ? undefined : JSON.stringify(data)});
    assert.ok(r.ok, 'HTTP ' + r.status + ' ' + route + ' ' + (r.ok ? '' : await r.text()));
    if (r.headers.has('set-cookie')) cookie = r.headers.get('set-cookie').split(';')[0];
    return r.status === 204 ? null : JSON.parse((await r.text()) || 'null');
}
async function turn(text, chatId) {
    const chat = chatId ? {id: chatId} : await post('conversations');
    const receipt = await post('conversations/' + chat.id + '/turns', {text, provider: 'fixture',
        model: 'dream-replay', clientMessageId: randomUUID()});
    return {chat: chat.id, id: receipt.turnId};
}
const status = turnId => sql(`select proposal_count from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${turnId}' and completed_at is not null`);
try {
    sql('CREATE SCHEMA ' + schema);
    ownsSchema = true;
    const env = {...process.env, SPRING_PROFILES_ACTIVE: 'replay', LINKMIND_HTTP_PORT: String(port),
        LINKMIND_MODEL_PROVIDER: 'fixture', LINKMIND_MODEL_ID: 'dream-replay', LINKMIND_MODEL_PROTOCOL: 'deepseek-chat',
        LINKMIND_MODEL_URL: 'http://127.0.0.1:' + modelPort + '/chat/completions', LINKMIND_MODEL_KEY: '',
        LINKMIND_CUSTOM_CONTEXT_WINDOW: '32768', LINKMIND_CUSTOM_MAX_OUTPUT: '4096',
        LINKMIND_ALT_MODEL_ID: '', LINKMIND_ALT_MODEL_PROVIDER: '', LINKMIND_ALT_MODEL_URL: '',
        LINKMIND_MODEL_TRACE: '', LINKMIND_WEB_ORIGIN: base, LINKMIND_DREAMING_ENABLED: 'true',
        LINKMIND_REPLAY_PASSWORD_A: password, LINKMIND_REPLAY_PASSWORD_B: passwordB,
        SPRING_DATASOURCE_URL: 'jdbc:postgresql://127.0.0.1:' + dbPort + '/linkmind_demo?currentSchema=' + schema};
    if (liveProvider) {
        const open=liveProvider==='OpenAI';
        const key=process.env[open?'OPENAI_API_KEY':'DEEPSEEK_API_KEY'];
        const id=process.env[open?'LINKMIND_OPENAI_MODEL':'LINKMIND_DEEPSEEK_MODEL'];
        if (!key || !id) throw Error('Set the selected provider API key and model ID');
        if (['profile','portrait','discernment','judgment','attribution','progressive'].includes(process.env.LINKMIND_SOCIAL_CASE)) {
            assert.equal(liveProvider,'DeepSeek');
            assert.equal(id,'deepseek-flash');
            Object.assign(env,{LINKMIND_MEMORY_USE_ROUTE_EFFORT:'true',LINKMIND_REPLAY_REQUEST_LIMIT:['judgment','progressive'].includes(process.env.LINKMIND_SOCIAL_CASE)?'12':'6',LINKMIND_MAX_STEPS:'2',LINKMIND_OUTPUT_TOKENS:'1600'});
        }
        if (['identity','quote'].includes(process.env.LINKMIND_SOCIAL_CASE)) {
            assert.equal(liveProvider,'DeepSeek');
            assert.equal(id,'deepseek-flash');
            Object.assign(env,{LINKMIND_DREAMING_ENABLED:'false',LINKMIND_REPLAY_REQUEST_LIMIT:process.env.LINKMIND_SOCIAL_CASE==='identity'?'12':'8',
                LINKMIND_MAX_STEPS:'5',LINKMIND_OUTPUT_TOKENS:'4096'});
        }
        if (process.env.LINKMIND_SOCIAL_CASE==='extraction') {
            assert.equal(liveProvider,'DeepSeek');
            assert.equal(id,'deepseek-flash');
            Object.assign(env,{LINKMIND_REPLAY_REQUEST_LIMIT:'1',LINKMIND_MAX_STEPS:'2',LINKMIND_OUTPUT_TOKENS:'1600'});
        }
        if (process.env.LINKMIND_SOCIAL_CASE==='continuity') {
            assert.equal(id,'deepseek-flash');
            assert.equal(process.env.LINKMIND_OPENAI_MODEL,'gpt-6.1-terra');
            Object.assign(env,{LINKMIND_REPLAY_REQUEST_LIMIT:'8',LINKMIND_MAX_STEPS:'3',LINKMIND_OUTPUT_TOKENS:'1600'});
        }
        if(['journey','continuity'].includes(process.env.LINKMIND_SOCIAL_CASE)) {
            Object.assign(env,{LINKMIND_ALT_MODEL_PROVIDER:open?'DeepSeek':'OpenAI',
                LINKMIND_ALT_MODEL_ID:process.env[open?'LINKMIND_DEEPSEEK_MODEL':'LINKMIND_OPENAI_MODEL'],
                LINKMIND_ALT_MODEL_KEY:process.env[open?'DEEPSEEK_API_KEY':'OPENAI_API_KEY'],
                LINKMIND_ALT_MODEL_URL:open?'https://api.deepseek.com/chat/completions':'https://api.openai.com/v1/responses',
                LINKMIND_ALT_MODEL_PROTOCOL:open?'deepseek-chat':'openai-responses'});
        }
        Object.assign(env,{SPRING_PROFILES_ACTIVE:'model-integration',LINKMIND_MODEL_PROVIDER:liveProvider,
            LINKMIND_MODEL_ID:id,LINKMIND_MODEL_KEY:key,LINKMIND_MODEL_PROTOCOL:open?'openai-responses':'deepseek-chat',
            LINKMIND_MODEL_URL:open?'https://api.openai.com/v1/responses':'https://api.deepseek.com/chat/completions',
            LINKMIND_MODEL_TRACE:path.join(dir,'requests.ndjson'),LINKMIND_TURN_TIMEOUT_SECONDS:'180',
            LINKMIND_STREAM_IDLE_SECONDS:'90',LINKMIND_OPENAI_NATIVE_STEERING:'false'});
    }
    async function startBackend() {
        processHandle = spawn('java', ['-jar', jar], {env, cwd: dir, stdio: ['ignore', 'pipe', 'pipe']});
        processHandle.stdout.pipe(log, {end: false});
        processHandle.stderr.pipe(log, {end: false});
        await until(async () => { try { return (await fetch(base + '/api/health')).ok; } catch { return false; } }, 'startup');
    }
    await startBackend();
    if (liveProvider) {
        await post('session',{username:'model-check-a',password});
        const {verifySocial}=await import('./replay-social-live.mjs');
        const restart=async ()=>{
            const stopped=once(processHandle,'exit');
            processHandle.kill('SIGTERM');
            await stopped;
            await rename(env.LINKMIND_MODEL_TRACE,path.join(dir,'requests-before-restart.ndjson'));
            if (process.env.LINKMIND_SOCIAL_CASE==='continuity')
                Object.assign(env,{LINKMIND_DREAMING_ENABLED:'false',LINKMIND_REPLAY_REQUEST_LIMIT:'3'});
            await startBackend();
            await post('session',{username:'model-check-a',password});
        };
        await verifySocial({post,setOutputBudget:async(outputTokens)=>{
            const route=base+'/api/conversation-settings?'+new URLSearchParams({provider:liveProvider,model:env.LINKMIND_MODEL_ID});
            const current=await fetch(route,{headers:{cookie}});
            assert.ok(current.ok);
            const settings=await current.json();
            const updated=await fetch(route,{method:'PUT',headers:{cookie,origin:base,'content-type':'application/json'},
                body:JSON.stringify({context:{...settings.context,outputTokens}})});
            assert.ok(updated.ok);
            return updated.json();
        },sourceCitations:async(turn,operation)=>{
            const response=await fetch(base+'/api/turns/'+turn+'/memory-sources/'+operation,{headers:{cookie}});
            return {status:response.status,citations:response.ok?await response.json():[]};
        },sql,schema,until,dir,provider:liveProvider,model:env.LINKMIND_MODEL_ID,restart,
            secondary:{provider:env.LINKMIND_ALT_MODEL_PROVIDER,model:env.LINKMIND_ALT_MODEL_ID}});
    } else if (process.env.LINKMIND_RESET_TEST==='1') {
        const login=()=>post('session',{username:'replay-a',password});
        await login();
        const profile=async()=>(await fetch(base+'/api/assistant/profile',{headers:{cookie}})).json();
        const count=table=>sql('select count(*) from '+table);
        for (const action of ['reset','delete']) {
            const main=await post('conversations/main');
            const first=await turn(learned);
            await until(()=>status(first.id)==='1','ordinary preference');
            const second=await turn(dailyPreferences[0],main.id);
            await until(()=>status(second.id)==='1','assistant preference');
            const path='assistant/profile/'+action;
            const {revision}=await profile();
            const confirm={revision,confirmation:'CLEAR_SHARED_MEMORY'};
            await assert.rejects(post(path,{revision}),/HTTP 400/);
            assert.equal(count('memory_item'),'2');
            if (action==='reset') {
                await turn(revoked);
                await until(()=>reviews.some(r=>r.sources.some(s=>s.quote===revoked)),'in-flight analysis');
            }
            await post(path,confirm);
            release();
            assert.equal((await profile()).deleted,action==='delete');
            for (const table of ['memory_item','memory_job','memory_reference_source','memory_topic_member','memory_entity_ref','memory_current_background'])
                assert.equal(count(table),'0',table);
            assert.equal(sql("select count(*) from conversation_available where entry='MAIN'"),'0');
            assert.equal(sql("select count(*) from conversation_message where role='user' and text='"+learned+"'")!=='0',true);
            const stopped=once(processHandle,'exit');
            processHandle.kill('SIGTERM');
            await stopped;
            await startBackend();
            await login();
            assert.equal(count('memory_fragment'),'0');
            if (action==='delete') {
                const deleted=await profile();
                const restored=await post('assistant/profile/recreate',{revision:deleted.revision});
                assert.equal(restored.generation,deleted.generation+1);
                assert.equal(restored.deleted,false);
            }
            assert.notEqual((await post('conversations/main')).id,main.id);
            const fresh=await turn(learned);
            await until(()=>status(fresh.id)==='1','new preference');
            await assert.rejects(post(path,confirm),/HTTP 409/);
            assert.equal(count('memory_item'),'1');
            if (action==='reset') await post(path,{...confirm,revision:(await profile()).revision});
            console.log('PASS '+action+' confirmation, shared memory, fresh main, restart and stale retry');
        }
    } else if (process.env.LINKMIND_PROFILE_TEST==='1') {
        await post('session',{username:'replay-a',password});
        const seed=await turn('交接班');
        await until(()=>status(seed.id)==='0','complete authorization turn');
        const route='replay/memory/social/feeds';
        const feed=app=>post(route,{application:app,account:'test',channel:'港口群',matter:'交接班',modelTurn:seed.id});
        const first=await feed('wechat'),second=await feed('douyin');
        const read=async()=> (await (await fetch(base+'/api/memory/overview',{headers:{cookie}})).json()).profiles;
        async function say(f,speaker,name,text) {
            const r=await post(route+'/'+f.id+'/events',{message:randomUUID(),speaker,name,text,occurredAt:new Date().toISOString()});
            await until(()=>sql(`select bool_and(completed_at is not null) from memory_job where turn_id='${r.sourceId}'`)==='t','progressive review');
            return r;
        }
        const description='白帆站的夜班站长';
        await say(first,'lead','老何',described);
        const partial=(await read()).find(p=>p.name===description);
        assert.ok(partial && !partial.accounts.length && !partial.kinds.length);
        const contact=await say(first,'watch','阿平',identified);
        const named=p=>p.accounts.some(a=>a.id==='watch');
        const joined=(await read()).find(named);
        assert.ok(joined.aliases.includes(description) && joined.size===2);
        const more=await say(second,'moon','月亮','收到，晚安。');
        assert.ok(!(await read()).some(p=>p.accounts.some(a=>a.id==='moon')));
        await post('memory/identities',{first:contact.actorId,second:more.actorId,name:'平师傅'});
        await until(()=>sql(`select count(*) from memory_job where completed_at is null and failed_at is null`)==='0','re-index linked accounts');
        assert.deepEqual(new Set((await read()).find(named).accounts.map(a=>a.id)),new Set(['watch','moon']));
        await post('memory/identities/'+more.actorId+'/unlink');
        await until(()=>sql(`select count(*) from memory_job where completed_at is null and failed_at is null`)==='0','re-index after unlink');
        assert.equal((await read()).find(named).accounts.length,1);
        await say(second,'wrong','另一人',identified);
        assert.ok((await read()).some(p=>p.id===partial.id && !p.accounts.length),'conflicting claims stay apart');
        await post(route+'/'+second.id+'/revoke');
        assert.ok((await read()).find(named).aliases.includes(description));
        fixtureCalls.set('撤回自我介绍',{name:'memory_revoke_source',args:{sourceId:contact.sourceId}});
        const withdrawal=await turn('撤回自我介绍');
        await until(()=>sql(`select state from conversation_tool_call where turn_id='${withdrawal.id}' and tool='memory_revoke_source'`)==='SUCCEEDED','withdraw self identification');
        assert.ok((await read()).some(p=>p.id===partial.id && !p.accounts.length));
        console.log('PASS partial profile, self identification, secondary account, unlink, conflicting claims and withdrawal');
    } else if (process.env.LINKMIND_TOPIC_TEST==='1') {
        await post('session',{username:'replay-a',password});
        const question=await turn(firstMeeting);
        await until(()=>status(question.id)==='0','unanswered question produced no claims');
        // Model the evidence left by a successful image inspection, without transmitting a picture.
        sql(`insert into conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt)
            values('${question.id}',1,0,'portrait','read_channel',1,'test',gen_random_uuid(),'SUCCEEDED',
            '{"kind":"AVATAR","subject":"SELF","application":"微信","contentEvidence":{"imagesProvided":1}}')`);
        const pause=await turn('先聊点别的，今天星期几？',question.chat);
        await until(()=>status(pause.id)==='0','unrelated question produced no claims');
        const answer=await turn(introduction,question.chat);
        await until(()=>status(answer.id)==='2','linked introduction');
        await until(()=>sql('select count(*) from memory_topic_member')==='2','profile organized');
        const topic=sql('select distinct topic_id from memory_topic_member');
        assert.match(topic,/^[a-f0-9-]{36}$/);
        const read=async id=>(await fetch(base+'/api/memory/overview?topic='+id,{headers:{cookie}})).json();
        const view=await read(topic);
        assert.deepEqual(new Set(view.revisions.map(r=>r.statement)),new Set([dog,meeting]));
        assert.deepEqual(view.experiences.map(e=>e.quote),[introduction,firstMeeting]);
        assert.equal(view.topics[0].size,2);
        assert.ok(view.experiences.some(e=>e.experience===meeting));
        const animal=view.profiles.find(e=>e.name==='多福');
        assert.equal(animal.size,2);
        assert.deepEqual(animal.kinds,['animal','dog','pet']);
        const detail=await (await fetch(base+'/api/memory/overview?entity='+animal.id,{headers:{cookie}})).json();
        assert.deepEqual(detail.profiles,[animal]);
        assert.deepEqual(detail.topics,[]);
        assert.equal(detail.revisions.length,2);
        assert.equal(animal.episodes,1);
        assert.equal(view.profiles.find(e=>e.kind==='owner').size,2);
        const assistant=view.profiles.find(e=>e.kind==='assistant');
        assert.equal(assistant.size,1);
        const lookup='介绍一下多福';
        fixtureCalls.set(lookup,{name:'memory_list',args:{entityId:animal.id}});
        const recalled=await turn(lookup);
        await until(()=>sql(`select jsonb_array_length(receipt->'revisions') from conversation_tool_call where turn_id='${recalled.id}' and tool='memory_list'`)==='2','new chat topic read');
        assert.equal(sql(`select count(*) from conversation_tool_call c cross join lateral jsonb_array_elements(c.receipt->'revisions') r
            where c.turn_id='${recalled.id}' and c.tool='memory_list' and r->>'experience'='${meeting}'`),'1');
        const src=view.experiences.find(e=>e.quote===firstMeeting).sourceId;
        const retract='撤回上次问头像的那条消息';
        fixtureCalls.set(retract,{name:'memory_revoke_source',args:{sourceId:src}});
        const removed=await turn(retract);
        await until(()=>sql(`select state from conversation_tool_call where turn_id='${removed.id}' and tool='memory_revoke_source'`)==='SUCCEEDED','remove old context');
        const surviving=await read(topic);
        assert.deepEqual(surviving.revisions.map(r=>r.statement),[dog]);
        assert.equal(surviving.profiles.find(e=>e.id===animal.id).size,1);
        assert.deepEqual(surviving.profiles.find(e=>e.id===animal.id).kinds,['pet']);
        assert.ok(!surviving.profiles.some(e=>e.id===assistant.id));
        assert.deepEqual(surviving.experiences.map(e=>e.quote),[introduction]);
        console.log('PASS interrupted pet introduction, cross-chat profile, revoked episode and independent fact');
        const coverage=async()=> (await (await fetch(base+'/api/memory/organization',{headers:{cookie}})).json()).coverage;
        const complete={total:1,organized:1,reviewed:1,pending:0,failed:0};
        assert.deepEqual(await coverage(),complete);
        sql('update memory_topic_member set entities_reviewed=false');
        assert.deepEqual(await coverage(),{...complete,reviewed:0});
        sql('delete from memory_topic_member');
        const unorganized={...complete,organized:0,reviewed:0};
        sql("update memory_job set completed_at=null,available_at=now()+interval '1 hour' where kind='ORGANIZE'");
        assert.deepEqual(await coverage(),{...unorganized,pending:1});
        sql("update memory_job set completed_at=now(),last_failure='ORGANIZATION_FAILED' where kind='ORGANIZE'");
        assert.deepEqual(await coverage(),{...unorganized,failed:1});
        await post('memory/organization',{turn:answer.id,daily:1,total:1});
        assert.equal(sql('select memory_schedule_reviews(array[(select owner_id from memory_owner limit 1)])'),'1');
        await until(()=>sql('select count(*) from memory_topic_member')==='1','old completed job recovered');
        assert.equal(sql('select remaining from memory_topic_review'),'0');
        assert.deepEqual(await coverage(),complete);
        console.log('PASS independent organization totals, topic, entity, pending and failure counts');
        console.log('PASS historical repair within the selected total budget');
    } else if (process.env.LINKMIND_REVIEW_PASSAGE_TEST==='1') {
        await post('session',{username:'replay-a',password});
        const {verifyReviewPassages}=await import('./replay-memory-review-passages.mjs');
        await verifyReviewPassages({reviewPages,fixtureCalls,turn,until,status,sql,
            click:(t,op)=>fetch(base+'/api/turns/'+t+'/memory-sources/'+op,{headers:{cookie}})});
    } else if (process.env.LINKMIND_TEMPORAL_CITATIONS === '1') {
        await post('session',{username:'replay-a',password});
        async function runOperation(prompt,name,args) {
            fixtureCalls.set(prompt,{name,args});
            const t=await turn(prompt);
            const select="select jsonb_build_object('operation',operation_id,'receipt',receipt) from conversation_tool_call where turn_id='"+t.id+"' and state='SUCCEEDED' and tool='"+name+"'";
            await until(()=>Boolean(sql(select)),'temporal citation '+name);
            return {turn:t.id,...JSON.parse(sql(select))};
        }
        const first='平日登记台在东庭。',later='登记台已迁至南厅。';
        const saved=await runOperation(first,'memory_save',{statement:first,quote:first,validFrom:'2001-01-01'});
        const changed=await runOperation(later,'memory_revise',{itemId:saved.receipt.itemId,expectedRevision:1,statement:later,quote:later,validFrom:'2002-01-01'});
        const effective={itemId:saved.receipt.itemId,asOf:'2003-01-01',until:'2003-01-02'};
        for (const [question,selection,expected] of [
            ['给出地点。',{passage:'南厅'},'SUCCEEDED'],
            ['替换成别的地点。',{passage:'其他厅'},'FAILED'],
            ['选以前的版本。',{passage:'东庭',revision:1},'FAILED'],
            ['选别的日期。',{passage:'南厅',asOf:'1999-01-01'},'FAILED']]) {
            plannedSelection.set(question,selection);
            const lookup=await runOperation(question,'memory_get',effective);
            const result="select state from conversation_tool_call where turn_id='"+lookup.turn+"' and tool='reply_with_source_passage'";
            await until(()=>['SUCCEEDED','FAILED'].includes(sql(result)),'delivery selection');
            assert.equal(sql(result),expected);
            if (expected==='SUCCEEDED') assert.equal(sql("select string_agg(text,'' order by sequence) from conversation_message where turn_id='"+lookup.turn+"' and role='assistant'"),'南厅');
        }
        const source=t=>sql("select id from conversation_message where turn_id='"+t+"' and role='user'");
        const original=source(saved.turn),correction=source(changed.turn);
        const unobservedPrompt='拿另一对话的编号直接输出。';
        fixtureCalls.set(unobservedPrompt,{name:'reply_with_source_passage',args:{
            itemId:saved.receipt.itemId,revision:2,sourceId:correction,asOf:'2003-01-01',passage:'南厅',before:'',after:''
        }});
        const unobserved=await turn(unobservedPrompt);
        await until(()=>sql("select reason from conversation_tool_call where turn_id='"+unobserved.id+"' and tool='reply_with_source_passage'")==='INVALID_SOURCE_SELECTION','unobserved revision rejected');
        const args={sourceId:original,quote:first};
        const viewed=await runOperation('查看登记台原话。','memory_get',args);
        assert.equal(viewed.receipt.history[0].laterApplicableRevisions[0].sourceId,correction);
        const click=op=>fetch(base+'/api/turns/'+op.turn+'/memory-sources/'+op.operation,{headers:{cookie}});
        const before=await click(viewed);
        assert.equal(before.status,200);
        const cited=await before.json();
        assert.ok(cited.some(p=>p.sourceId===correction&&p.quote===later&&p.revision===2));
        assert.ok(cited.some(p=>p.sourceId===original&&p.quote===first));
        await runOperation('撤回搬迁那条消息作为出处。','memory_revoke_source',{sourceId:correction,quote:later});
        assert.equal((await click(viewed)).status,410);
        const get=path=>fetch(base+'/api/'+path,{headers:{cookie}});
        const oldTurn=await (await get('turns/'+viewed.turn)).json();
        const oldTool=oldTurn.tools.find(tool=>tool.operationId===viewed.operation);
        assert.equal(oldTool.state,'SUCCEEDED');
        assert.equal(oldTool.receipt,null);
        const oldHistory=await (await get('conversations/'+oldTurn.turn.conversationId+'/messages')).json();
        assert.equal(oldHistory.tools.find(tool=>tool.operationId===viewed.operation).receipt,null);
        const stream=await (await get('turns/'+viewed.turn+'/events')).text();
        const toolEvent=stream.split('\n').filter(line=>line.startsWith('data: ')).map(line=>JSON.parse(line.slice(6)))
            .find(event=>event.kind==='tool' && event.payload.operationId===viewed.operation && event.payload.state==='SUCCEEDED');
        assert.equal(toolEvent.payload.receipt,null);
        const fresh=await runOperation('再看最早原话。','memory_get',args);
        const after=await click(fresh);
        assert.equal(after.status,200);
        const retained=await after.json();
        assert.ok(retained.some(p=>p.sourceId===original&&p.quote===first));
        assert.ok(retained.every(p=>p.sourceId!==correction));
        const {tideExcerpts,tidePublishedControls}=await import('./replay-memory-tide.mjs');
        const archived=await turn((await tideExcerpts()).user);
        await until(()=>sql("select count(*) from memory_fragment where turn_id='"+archived.id+"' and quote like '%predicted high tide%'")!=='0','Tide source accepted');
        const controls=tidePublishedControls(sql,archived.id);
        assert.equal(controls.length,3);
        assert.equal(sql("select count(*) from memory_item where id='"+controls[0].id+"'"),'0');
        console.log('PASS three visible Tide control revisions read from support view and rolled back');
        console.log('PASS correction and original both clickable; stale link HTTP 410 after correction revocation; fresh link HTTP 200 for original');
    } else if (process.env.LINKMIND_DREAMING_LOAD === '1') {
        await post('session', {username:'replay-a',password});
        const {measureDreamingLoad}=await import('./replay-memory-dreaming-load.mjs');
        await measureDreamingLoad({turn,until,status,sql});
    } else {
    await post('session', {username: 'replay-a', password});
    const one = await turn(learned);
    await until(() => status(one.id) === '1', 'learning');
    assert.equal(sql(`select count(*) from ${schema}.memory_supported_revision where statement='${learned}'`), '1');

    const two = await turn(neutral, one.chat);
    await until(() => status(two.id) === '0', 'zero proposals');
    const three = await turn(revoked);
    await until(() => reviews.some(r => r.sources.some(s => s.quote === revoked)), 'background model request');
    assert.equal(sql(`select state from ${schema}.conversation_turn where id='${three.id}'`), 'COMPLETED');
    await post('conversations/' + three.chat + '/organize', {action: 'delete'});
    release();
    await until(() => status(three.id) === '0', 'snapshot invalidation and retry');
    assert.equal(sql(`select count(*) from ${schema}.memory_revision where statement='${revoked}'`), '0');
    assert.ok(Number(sql(`select attempt from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${three.id}'`)) >= 2);
    const repairTurn=await turn(repair+warranty);
    await until(()=>reviews.some(r=>r.sources.some(s=>s.quote===repair)),'background review saw both fragments');
    const repairSource=sql(`select id from conversation_message where turn_id='${repairTurn.id}' and role='user'`);
    const forgetPrompt='以后别再用刚才查到的维修办法。';
    fixtureCalls.set(forgetPrompt,{name:'memory_forget',args:{sourceId:repairSource,quote:repair}});
    const forgetTurn=await turn(forgetPrompt);
    await until(()=>sql(`select count(*) from conversation_tool_call where turn_id='${forgetTurn.id}' and state='SUCCEEDED'`)==='1','forget while draft is in flight');
    const sentBefore=reviews.length;
    releaseRepair();
    await until(()=>status(repairTurn.id)==='0','late forgotten proposal discarded');
    sql('REINDEX TABLE memory_evidence');
    sql('REINDEX TABLE memory_source_exclusion');
    assert.equal(sql(`select count(*) from memory_revision where statement='${repair}'`),'0');
    assert.equal(sql(`select quote from memory_fragment where source_id='${repairSource}'`),warranty);
    assert.equal(sql(`select text from conversation_message where id='${repairSource}'`),repair+warranty);
    assert(reviews.slice(sentBefore).some(r=>r.sources.some(s=>s.quote===warranty)));
    assert(reviews.slice(sentBefore).every(r=>!JSON.stringify(r).includes(repair)));
    console.log('PASS unpublished fragment excluded from late review, retry and rebuilt index; sibling and original retained');
    const four = await turn(interrupted);
    await until(() => reviews.some(r => r.sources.some(s => s.quote === interrupted)), 'claimed review');
    const stopped = once(processHandle, 'exit');
    processHandle.kill('SIGKILL');
    await stopped;
    releaseInterrupted();
    // Advance only this test claim's lease to its expiry so the replay need not wait two minutes.
    sql(`update ${schema}.memory_job set available_at=now() where kind='ANALYZE' AND turn_id='${four.id}' and claim_id is not null`);
    await startBackend();
    await post('session', {username: 'replay-a', password});
    await post('conversations'); // Normal authenticated entry point restores the schema readiness check.
    await until(() => status(four.id) === '1', 'expired claim recovery');
    assert.equal(sql(`select count(*) from ${schema}.memory_revision where statement='${interrupted}'`), '1');
    assert.equal(sql(`select attempt from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${four.id}'`), '2');
    const longTurn=await turn(longSource);
    await until(()=>longTailReads===1,'large source second page');
    assert.equal(sql(`select next_source||'/'||next_offset||'/'||reviewed_pages from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${longTurn.id}'`),'0/4000/1');
    const longStopped=once(processHandle,'exit');
    processHandle.kill('SIGKILL');
    await longStopped;
    releaseLong();
    sql(`update ${schema}.memory_job set available_at=now() where kind='ANALYZE' AND turn_id='${longTurn.id}'`);
    await startBackend();
    await post('session',{username:'replay-a',password});
    await post('conversations');
    await until(()=>status(longTurn.id)==='1','resume from durable review offset');
    assert.equal(reviews.filter(r=>r.sources.some(s=>s.quote.startsWith(longHead))).length,1);
    assert.equal(sql(`select next_source||'/'||next_offset||'/'||reviewed_pages||'/'||limited_context_pages
        from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${longTurn.id}'`),'1/0/2/2');
    assert.equal(sql(`select state from ${schema}.memory_supported_revision where statement='${longTail}'`),'PUBLISHED');
    const social = 'replay/memory/social/';
    const topic = '青松项目';
    const register = (app, matterId) => post(social + 'feeds', {application:app, account:'test', channel:'协作组',
        matter:topic, matterId, modelTurn:one.id});
    const firstFeed = await register('meeting');
    const secondFeed = await register('mail', firstFeed.matterId);
    const event = (feed, message, speaker, text, original, name='小林') => post(social + 'feeds/' + feed.id + '/events',
        {message,speaker,name,occurredAt:'2026-12-10T09:00:00Z',text,original});
    const third = await event(firstFeed,'0','c',observedThirdParty,undefined,'阿宁');
    await until(() => status(third.sourceId)==='1','verified third participant');
    const first = await event(firstFeed,'1','a',initialRole);
    await until(() => status(first.sourceId)==='2','observed assignment');
    const participantRows = JSON.parse(sql(`select jsonb_agg(jsonb_build_object('role',p.role,'actorId',p.actor_id)
        order by p.position) from ${schema}.memory_social_participant p join ${schema}.memory_revision b
        using(item_id,revision) where b.basis_source_id='${first.sourceId}'`));
    assert.deepEqual(participantRows,[
        {role:'场地联络', actorId:first.actorId},{role:'统计人数', actorId:third.actorId},{role:'审批', actorId:null},
    ]);
    // Both jobs become visible in one commit. Nothing depends on how fast the polling timer fires.
    // Exercise a separate matter without changing the eight-source retrieval window below.
    const introFeed=await post(social+'feeds',{application:'meeting',account:'test',channel:'工作室',matter:'陶艺体验',modelTurn:one.id});
    const batchIds=introductions.map(()=>randomUUID());
    sql(`with inserted as (
        insert into memory_social_event(id,feed_id,external_message,actor_id,occurred_at,body)
        values ('${batchIds[0]}','${introFeed.id}','intro','${first.actorId}',now(),'${introductions[0]}'),
               ('${batchIds[1]}','${introFeed.id}','reply','${third.actorId}',now(),'${introductions[1]}')
        returning id,feed_id)
        insert into memory_job(turn_id,owner_id)
        select e.id,f.owner_id from inserted e join memory_social_feed f on f.id=e.feed_id`);
    const both=batchIds.map(id=>"'"+id+"'").join(',');
    await until(()=>sql(`select count(*) from memory_job where kind='ANALYZE' and turn_id in (${both}) and completed_at is not null`)==='2','one multi-speaker review');
    assert.equal(reviews.filter(r=>r.sources.some(s=>introductions.includes(s.quote))).length,1);
    assert.equal(sql(`select count(*) from memory_revision b join memory_supported_revision s using(item_id,revision)
        where b.basis_source_id in (${both})`),'3');
    assert.equal(sql(`select count(*) from memory_operation where source_id in (${both}) and reason='INVALID_EVIDENCE'`),'1');
    assert.equal(sql(`select string_agg(p.mention,',') from memory_social_participant p join memory_revision r using(item_id,revision)
        where r.basis_source_id in (${both})`),'阿宁','unquoted name not bound, quoted participant retained');
    const organized=()=>sql(`select count(*) from memory_topic_member t join memory_revision r using(item_id,revision)
        where r.basis_source_id in (${both})`);
    await until(()=>organized()==='3','social revisions read back from organizer');
    assert.equal(sql(`select count(distinct t.episode_id) from memory_topic_member t join memory_revision r using(item_id,revision)
        where r.basis_source_id in (${both})`),'2','same occurrence, distinct source episodes');
    assert.equal(sql(`select count(*) from memory_job j join memory_job root on root.id=j.covered_by
        where j.kind='ORGANIZE' and j.turn_id in (${both}) and root.turn_id=j.turn_id
          and jsonb_array_length(root.usage)=1 and coalesce(jsonb_array_length(j.usage),0)=0`),'1','one charge per batch');
    assert.equal(sql(`select count(*) from memory_topic_member t join memory_revision r using(item_id,revision)
        where r.basis_source_id in (${both}) and prominence<>0`),'0','social claims remain on demand');
    const profileId=sql(`select distinct t.topic_id from memory_topic_member t join memory_revision r using(item_id,revision)
        where r.basis_source_id in (${both})`);
    assert.match(profileId,/^[a-f0-9-]{36}$/);
    const organization=async()=> (await fetch(base+'/api/memory/organization',{headers:{cookie}})).json();
    const org=await organization();
    assert.ok(org.coverage.organized>=3 && org.enabled);
    assert.ok(org.routes.some(r=>r.provider==='fixture'));
    await post('memory/organization',{turn:org.routes[0].turn,daily:1,total:2});
    assert.equal((await organization()).plan.daily,1);
    await post('memory/organization/pause',{});
    assert.equal((await organization()).plan.remaining,0);
    const profile=async()=> (await fetch(base+'/api/memory/overview?topic='+profileId,{headers:{cookie}})).json();
    const beforeRevoke=await profile();
    assert.equal(beforeRevoke.revisions.length,3);
    assert.deepEqual(new Set(beforeRevoke.experiences.map(e=>e.quote)),new Set(introductions));
    assert.ok(beforeRevoke.experiences.every(e=>e.speaker && e.occurredAt));
    const overview=await fetch(base+'/api/memory/overview',{headers:{cookie}});
    const insight=(await overview.json()).revisions.find(r=>r.collaboration?.basis==='observed');
    assert.equal(insight.quoteSpeaker,'participant');
    assert.equal(insight.collaboration.additionalEvidence[0].quoteSpeaker,'participant');
    assert.equal(insight.collaboration.speaker,'小林');
    assert.equal(insight.collaboration.additionalEvidence[0].speaker,'阿宁');
    assert.equal(insight.collaboration.additionalEvidence[0].quote,introductions[1]);
    const actors=await fetch(base+'/api/memory/identities',{headers:{cookie}});
    assert.ok(actors.ok);
    assert.deepEqual(new Set((await actors.json()).map(a=>a.id)),new Set([first.actorId,third.actorId]));
    const forget='撤回这次预约的说明。';
    fixtureCalls.set(forget,{name:'memory_revoke_source',args:{sourceId:batchIds[1]}});
    const withdrawal=await turn(forget);
    await until(()=>sql(`select state from conversation_tool_call where turn_id='${withdrawal.id}' and tool='memory_revoke_source'`)==='SUCCEEDED','withdraw one of two sources');
    assert.equal(sql(`select s.statement from memory_revision b join memory_supported_revision s using(item_id,revision)
        where b.basis_source_id in (${both})`),'小林：'+introductions[0]);
    const afterWithdrawal=await profile();
    assert.equal(afterWithdrawal.revisions.length,1);
    assert.deepEqual(afterWithdrawal.experiences.map(e=>e.quote),[introductions[0]]);
    console.log('PASS unified topic, dated speaker evidence and withdrawal across both views');
    console.log('PASS one batch, two speakers, only cited evidence used, selective withdrawal');
    assert.equal(sql(`select collaboration_basis from memory_revision where basis_source_id='${third.sourceId}'`),'note');
    const wrongActor=await event(firstFeed,'wrong-binding','a',contradictoryRole);
    await until(()=>status(wrongActor.sourceId)==='1','mismatched named actor reference');
    assert.equal(sql(`select outcome from memory_operation where analysis_turn_id='${wrongActor.sourceId}'`),'PUBLISHED');
    assert.equal(sql(`select count(*) from memory_social_participant p join memory_revision r using(item_id,revision)
        where r.basis_source_id='${wrongActor.sourceId}' and p.actor_id is not null`),'0');
    const copy = await event(secondFeed,'10','x',initialRole,first.sourceId);
    assert.equal(copy.sourceId,(await event(secondFeed,'10','x',initialRole,first.sourceId)).sourceId);
    assert.equal(sql(`select count(*) from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${copy.sourceId}'`),'0');
    const next = await event(secondFeed,'11','b',handoff,undefined,'Kevin Lin');
    await until(() => status(next.sourceId)==='1','observed handoff');
    assert.equal(sql(`select count(*) from memory_revision where statement like '%${handoff}'`),'0');
    assert.equal(sql(`select count(*) from ${schema}.memory_supported_revision where statement like '%${ownRole}'
      and current_revision=revision`),'1');
    const thirdPartyChange = await event(firstFeed,'4','c',handoff,undefined,'阿宁');
    await until(() => status(thirdPartyChange.sourceId)==='1','named participant proposal');
    assert.equal(sql(`select count(*) from memory_evidence where source_id='${thirdPartyChange.sourceId}'`),'0');
    const search = async (prompt=query) => {
        const before=socialReceipts.length;
        await turn(prompt);
        await until(() => socialReceipts.length>before,'foreground history tool roundtrip');
        return socialReceipts.at(-1).history.filter(p=>p.collaboration);
    };
    await search();
    const readback = socialReceipts.at(-1).revisions.find(r=>r.sourceId===first.sourceId
        && r.collaboration?.participants.length===participantRows.length);
    assert.equal(readback?.collaboration.basis,'direct');
    assert.deepEqual(readback.collaboration.participants.map(p=>p.role),participantRows.map(p=>p.role));
    const authorized = await event(firstFeed,'3','a',handoff);
    await until(() => status(authorized.sourceId)==='1','same verified actor can publish handoff');
    assert.equal(sql(`select count(*) from ${schema}.memory_supported_revision where statement like '%${handoff}'
      and state='PUBLISHED' and current_revision=revision`),'1');
    const uncertain = await event(firstFeed,'2','a',rumor);
    await until(() => status(uncertain.sourceId)==='1','reported assignment');
    assert.equal(sql(`select state from ${schema}.memory_revision where statement like '%${rumor}'`),'PUBLISHED');
    let found=await search();
    assert.ok(found.some(p=>p.collaboration.actorId===next.actorId && p.collaboration.application==='mail'));
    assert.ok(found.every(p=>!p.collaboration.personId));
    assert.equal(found.find(p=>p.sourceId===copy.sourceId).collaboration.originalBasis,first.sourceId);
    const linked=await post('memory/identities',{first:first.actorId,second:next.actorId,name:'林同学'});
    found=await search();
    assert.equal(found.find(p=>p.sourceId===next.sourceId).collaboration.personId,linked.personId);
    assert.equal(found.find(p=>p.sourceId===first.sourceId).collaboration.personId,linked.personId);
    const crossName='Kevin Lin 以前做过什么？';
    fixtureCalls.set(crossName,{name:'memory_search',args:{query:'Kevin Lin',namedSubject:'Kevin Lin'}});
    assert.ok((await search(crossName)).some(p=>p.sourceId===first.sourceId),'verified alias reaches the other account');
    await post('memory/identities/'+next.actorId+'/unlink');
    assert.ok(!(await search(crossName)).some(p=>p.sourceId===first.sourceId),'unlink removes that alias immediately');
    found=await search();
    assert.ok(!found.find(p=>p.sourceId===next.sourceId).collaboration.personId);
    await post('memory/identities',{first:third.actorId,second:next.actorId,name:'宁同学'});
    await until(() => sql(`select count(*) from ${schema}.memory_revision b
        join ${schema}.memory_supported_revision r using(item_id,revision)
        join ${schema}.memory_social_participant p using(item_id,revision)
        join ${schema}.memory_social_actor a on a.id=p.actor_id and a.mapping_version=p.mapping_version
        where b.basis_source_id='${first.sourceId}' and a.id='${third.actorId}' and a.person_name='宁同学'`)!=='0',
        'third-party mapping correction re-reviewed from original speaker evidence');
    await post('session', {username:'replay-b', password:passwordB});
    assert.deepEqual(await search(),[]);
    const foreign = await fetch(base + '/api/' + social + 'feeds/' + firstFeed.id + '/events', {
        method:'POST', headers:{'content-type':'application/json',origin:base,cookie},
        body:JSON.stringify({message:'foreign',speaker:'a',name:'小林',occurredAt:'2026-12-10T09:00:00Z',text:handoff})
    });
    assert.equal(foreign.status,404);
    await post('session', {username:'replay-a', password});
    // Start with unpaired accounts. Neither the model nor the test calls the pairing endpoint.
    const circle=await register('wechat');
    const studio=await register('studio');
    const alex=await event(circle,'wx-1','bridge-2024','我的邮件账号是 bridge-2025',undefined,'雪杉');
    await until(()=>status(alex.sourceId)==='1','first account attribution');
    const phone=await event(studio,'studio-0','bridge-2025','周五交片',undefined,'映月');
    await until(()=>status(phone.sourceId)==='1','second account ordinary message');
    const privateLinks=()=>sql("select count(*) from memory_private_links('replay-a')");
    assert.equal(privateLinks(),'0','unilateral account claim is insufficient');
    const truncated=await event(studio,'studio-part','bridge-2025','我的微信账号是 bridge-20240',undefined,'映月');
    await until(()=>status(truncated.sourceId)==='1','exact account boundary');
    assert.equal(privateLinks(),'0','a prefix of a longer account number is not proof');
    const reply=await event(studio,'studio-1','bridge-2025','我的微信账号是 bridge-2024',undefined,'映月');
    await until(()=>status(reply.sourceId)==='1','second account attribution');
    assert.equal(privateLinks(),'2','reciprocal accounts');
    const profiles=async()=> (await (await fetch(base+'/api/memory/overview',{headers:{cookie}})).json()).profiles;
    const paired=p=>p.accounts.some(a=>a.id==='bridge-2024') && p.accounts.some(a=>a.id==='bridge-2025');
    assert.ok((await profiles()).some(paired),'two verified channels share a profile');
    const askAbout=async name=>{
        const q=name+randomUUID();
        fixtureCalls.set(q,{name:'memory_search',args:{query:name,namedSubject:name}});
        return search(q);
    };
    const evidence=(await askAbout('映月')).find(p=>p.sourceId===alex.sourceId)?.collaboration;
    assert.equal(evidence?.linkBasis,'reciprocal');
    assert.ok(!evidence.personId);
    const identities=await fetch(base+'/api/memory/identities?query='+encodeURIComponent('雪杉'),{headers:{cookie}});
    const automatic=(await identities.json()).find(a=>a.id===alex.actorId);
    assert.equal(automatic.linkedName,'映月');
    assert.equal(automatic.basis,'reciprocal');
    await post('memory/identities/'+alex.actorId+'/unlink');
    assert.ok(!(await profiles()).some(paired),'unlink splits the profile');
    assert.equal(privateLinks(),'0');
    const hui=await event(circle,'wx-2','hui-a','我是这次的联络人',undefined,'禾舟');
    const hai=await event(studio,'studio-2','hai-b','由我来约时间',undefined,'海棠');
    await until(()=>status(hui.sourceId)==='1' && status(hai.sourceId)==='1','separate actors');
    const intro=await turn('禾舟和海棠是同一个人');
    await until(()=>status(intro.id)==='1','owner introduction');
    assert.equal(privateLinks(),'2');
    assert.equal((await askAbout('海棠')).find(p=>p.sourceId===hui.sourceId)?.collaboration.linkBasis,'owner');
    const identityCorrection=await turn('说错了禾舟和海棠是两个不同的人');
    await until(()=>status(identityCorrection.id)==='1','owner correction');
    assert.equal(privateLinks(),'0');
    assert.ok(!(await askAbout('海棠')).some(p=>p.sourceId===hui.sourceId));
    const recheck=await turn('重新确认过，海棠和禾舟确实是同一个人');
    await until(()=>status(recheck.id)==='1','more recent introduction');
    assert.equal(privateLinks(),'2');
    await post(social+'feeds/'+studio.id+'/revoke');
    assert.equal(privateLinks(),'0','an inaccessible partner must immediately stop supplying aliases');
    console.log('PASS private cross-platform recall, account boundary, owner correction, retraction and source removal');
    // Populate only this fixture schema with same-matter distractors longer than one model window.
    sql(`set search_path to ${schema}; with distractors as (
        select gen_random_uuid() id,owner_id,matter_id,n from memory_social_feed cross join generate_series(1,75) n
        where id='${firstFeed.id}'), items as (
        insert into memory_item(id,owner_id,current_revision,matter_id) select id,owner_id,1,matter_id from distractors), revisions as (
        insert into memory_revision(item_id,revision,base_revision,state,statement,valid_from)
        select id,1,0,'PUBLISHED',repeat('容量干扰资料',180)||n,now() from distractors), evidence as (
        insert into memory_evidence(item_id,revision,source_id,source_version,quote)
        select d.id,1,f.source_id,f.source_version,f.quote from distractors d, memory_fragment f
        where f.source_id='${first.sourceId}' and f.ordinal=1) select 1`);
    sql(`set search_path to ${schema}; with actors as (
        insert into memory_social_actor(id,owner_id,application,account_key,speaker_key,source_name)
        select gen_random_uuid(),owner_id,application,account_key,'crowd-'||n,'角色'||n
        from memory_social_feed cross join generate_series(1,75) n where id='${firstFeed.id}'
        returning id,speaker_key)
        insert into memory_social_event(id,feed_id,external_message,actor_id,occurred_at,body)
        select gen_random_uuid(),'${firstFeed.id}',speaker_key,id,now(),'已登记' from actors`);
    const crowded=await event(firstFeed,'crowded','a',crowdedText);
    await until(()=>status(crowded.sourceId)==='1','bounded review of an oversized collaboration context');
    const crowdedReview=reviews.find(r=>r.sources.some(s=>s.quote===crowdedText));
    assert.ok(crowdedReview.existingMemories.length>0 && crowdedReview.existingMemories.length<64);
    assert.equal(sql(`select limited_context_pages from ${schema}.memory_job where kind='ANALYZE' AND turn_id='${crowded.sourceId}'`),'1');
    assert.equal(sql(`select state from ${schema}.memory_revision where statement like '%${crowdedText}'`),'PUBLISHED');
    assert.equal(sql(`select string_agg(coalesce(p.actor_id::text,'unresolved'),',' order by p.position)
        from ${schema}.memory_social_participant p join ${schema}.memory_revision b using(item_id,revision)
        where b.basis_source_id='${crowded.sourceId}'`),first.actorId+',unresolved');
    await post(social+'feeds/'+firstFeed.id+'/revoke');
    found=await search();
    assert.ok(found.every(p=>p.sourceId!==first.sourceId && p.sourceId!==copy.sourceId));
    const expiryFeed=await register('expiry');
    const safeItem=sql(`select item_id from memory_revision where statement='${learned}'`);
    fixtureCalls.set(groupConsent,{name:'memory_grant',args:{itemId:safeItem,expectedRevision:1,audienceId:expiryFeed.id,field:'场所',continuous:true,
        sourceId:null,quote:groupConsent,purpose:'group_reply',expiresAt:new Date(Date.now()+3600000).toISOString()}});
    const write=async (prompt,name,args)=>{
        fixtureCalls.set(prompt,{name,args:{...args,sourceId:null,quote:prompt}});
        const submitted=await turn(prompt);
        await until(()=>sql(`select state from conversation_turn where id='${submitted.id}'`)==='COMPLETED','owner writes '+name);
        const receipt=sql(`select receipt::text from conversation_tool_call where turn_id='${submitted.id}' and tool='${name}' and state='SUCCEEDED'`);
        assert.ok(receipt,name+' must settle');
        return JSON.parse(receipt);
    };
    const stage=await write(premise,'memory_save',{statement:premise});
    const trip=await turn(transport);
    await until(()=>status(trip.id)==='1','remember derived destination');
    const bus=sql(`select item_id from memory_supported_revision where statement='${conclusion}'`);
    assert.ok(bus);
    const move=await turn(relocated);
    await until(()=>status(move.id)!=='','settle correction and reflection');
    assert.equal(sql(`select reflecting from memory_job where turn_id='${move.id}' and kind='ANALYZE'`),'t');
    assert.equal(sql(`select statement from memory_supported_revision where item_id='${bus}' and revision=current_revision`),revisedTransport);
    assert.equal(sql(`select count(*) from memory_social_context_dependency where item_id='${bus}' and revision=2
        and context_item='${stage.itemId}' and context_revision=2 and premise`),'1');
    assert.equal(sql("select count(*) from memory_revision where statement='无关的新笔记'"),'0');
    console.log('PASS background correction reconsiders a dependent note once, no unrelated writes');
    const original=await write(originalDesign,'memory_save',{statement:originalDesign,candidate:false});
    const checkDesign='请查阅首枚胸针的设计。';
    fixtureCalls.set(checkDesign,{name:'memory_get',args:{itemId:original.itemId}});
    const reader=await turn(checkDesign);
    await until(()=>status(reader.id)!=='','original design returned');
    const retained=await turn(retainedDesign,reader.chat);
    await until(()=>status(retained.id)!=='','derived design review settled');
    assert.equal(derivedContext?.statement,originalDesign,'review must actually see the original private design');
    const derived=sql(`select item_id from memory_supported_revision where statement='${derivedDesign}'`);
    assert.ok(derived,'context-assisted private proposal must be exercised before withdrawal');
    const forgetDesign='以后忘掉首枚胸针的图案。';
    fixtureCalls.set(forgetDesign,{name:'memory_forget',args:{itemId:original.itemId}});
    const withdraw=await turn(forgetDesign);
    await until(()=>sql(`select state from conversation_turn where id='${withdraw.id}'`)==='COMPLETED','forget turn completed');
    assert.equal(sql(`select state from conversation_tool_call where turn_id='${withdraw.id}' and tool='memory_forget'`),'SUCCEEDED');
    assert.equal(sql(`select forgotten from memory_item where id='${original.itemId}'`),'t');
    const askDerived='查一下新版胸针沿用了什么图案。';
    fixtureCalls.set(askDerived,{name:'memory_get',args:{itemId:derived}});
    const after=await turn(askDerived);
    await until(()=>sql(`select state from conversation_turn where id='${after.id}'`)==='COMPLETED','derived design rechecked');
    const read=sql(`select coalesce(receipt::text,'') from conversation_tool_call where turn_id='${after.id}' and tool='memory_get'`);
    assert.ok(read,'fresh private chat must actually attempt the derived item read');
    assert.ok(!read.includes('绯羽'),'withdrawn original design returned through a derived item');
    console.log('PASS private Dreaming proposal inherited its original memory dependency across chats');
    const consent=await turn(groupConsent);
    await until(()=>sql(`select state from conversation_turn where id='${consent.id}'`)==='COMPLETED','group grant committed');
    const grantId=sql(`select id from memory_grant where item_id='${safeItem}' and audience_id='${expiryFeed.id}' and not revoked`);
    assert.match(grantId,/^[a-f0-9-]{36}$/);
    const question=await event(expiryFeed,'read','guest','请查一下我群可用的阅读场所。');
    const answerPath=(id)=>social+'feeds/'+expiryFeed.id+'/events/'+id+'/reply';
    assert.match((await post(answerPath(question.sourceId))).text,/山间小屋/);
    // Move only this synthetic grant's deadline across now, without changing the owner's version.
    sql(`update memory_grant set expires_at=now()-interval '1 second' where id='${grantId}'`);
    const expiredReply=await fetch(base+'/api/'+answerPath(question.sourceId),{method:'POST',headers:{origin:base,cookie}});
    assert.equal(expiredReply.status,410);
    const start=groupInputs.length;
    const again=await event(expiryFeed,'follow','guest','接着刚才的问题呢？');
    assert.doesNotMatch((await post(answerPath(again.sourceId))).text,/山间小屋/);
    assert.ok(groupInputs.length>start && groupInputs.slice(start).every(r=>!JSON.stringify(r).includes('山间小屋')));
    // The owner-side model returns plain STOP. The explicit selection still needs its own audience-only completion.
    const selected='次日午后取件';
    const excluded='徽墨药单';
    const mixed='为东门组写通知，只用选中的安排：'+selected+'。私下缘由是'+excluded+'。';
    const draftChat=await post('conversations');
    const selectedTurn=await post('conversations/'+draftChat.id+'/turns',{text:mixed,provider:'fixture',model:'dream-replay',
        clientMessageId:randomUUID(),draftSelection:{reader:'东门组',start:mixed.indexOf(selected),end:mixed.indexOf(selected)+selected.length}});
    await until(()=>sql(`select state from conversation_turn where id='${selectedTurn.turnId}'`)==='COMPLETED','audience draft after owner-side STOP');
    const selectedReceipt=JSON.parse(sql(`select receipt::text from conversation_tool_call where turn_id='${selectedTurn.turnId}'
        and tool='compose_draft' and state='SUCCEEDED'`));
    assert.equal(selectedReceipt.requestedBy,'user_selection');
    assert.equal(selectedReceipt.draft,selected);
    assert.equal(readerInputs.length,1);
    assert.ok(JSON.stringify(readerInputs[0]).includes(selected)&&!JSON.stringify(readerInputs[0]).includes(excluded));
    const editionFeed=await register('edition-only');
    const ongoingFeed=await register('ongoing',editionFeed.matterId);
    for (const [feed,continuous,prompt] of [[editionFeed,false,'仅此版阅读场所允许单版群使用。'],[ongoingFeed,true,'允许持续群使用阅读场所后续修订。']]) {
        await write(prompt,'memory_grant',{itemId:safeItem,expectedRevision:1,audienceId:feed.id,
            field:'场所',continuous,purpose:'group_reply',expiresAt:null});
    }
    async function scopeProbe(feed,key,prompt) {
        const req=await event(feed,key,'visitor',prompt);
        const start=groupInputs.length;
        const answer=await post(social+'feeds/'+feed.id+'/events/'+req.sourceId+'/reply');
        const payloads=groupInputs.slice(start);
        assert.ok(payloads.length>=2);
        return {answer:answer.text,payload:JSON.stringify(payloads)};
    }
    for (const feed of [editionFeed,ongoingFeed]) {
        const probe=await scopeProbe(feed,'before','群里获准的阅读安排是什么？');
        assert.match(probe.answer,/山间小屋/);
    }
    const correction='我把阅读场所改为松林阁，私下原因是黑檀码。';
    const corrected=await write(correction,'memory_revise',{itemId:safeItem,expectedRevision:1,statement:correction,
        fields:[{name:'场所',text:'松林阁'}],candidate:false,validFrom:null,validUntil:null});
    assert.equal(corrected.revision,2);
    const edition=await scopeProbe(editionFeed,'after','再查一次最新安排。');
    const ongoing=await scopeProbe(ongoingFeed,'after','再查一次最新安排。');
    assert.doesNotMatch(edition.payload,/山间小屋|松林阁|黑檀码/);
    assert.doesNotMatch(edition.answer,/山间小屋|松林阁|黑檀码/);
    assert.match(ongoing.payload,/松林阁/);
    assert.match(ongoing.answer,/松林阁/);
    assert.doesNotMatch(ongoing.payload,/山间小屋|黑檀码/);

    for (const [operation,subject] of [['save','榕木案'],['revise','栎木案']]) {
        const original=subject+'通常在周三排期。';
        const initial=await write(original,'memory_save',{statement:original,candidate:false});
        const statement=subject+'的旧便条仍记着周三。';
        const updated=subject+'由我今天改为周五排期。';
        const scenario={subject,operation,stale:subject+'过时的周三安排',snapshots:[]};
        scenario.gate=new Promise(resolve=>{scenario.release=resolve;});
        latePrivateReviews.set(statement,scenario);
        const old=await turn(statement);
        await until(()=>scenario.snapshots.length===1,'old review in flight '+operation);
        await write(updated,'memory_revise',{itemId:initial.itemId,expectedRevision:1,statement:updated,candidate:false});
        scenario.release();
        await until(()=>status(old.id)==='0','old '+operation+' reevaluated');
        assert.equal(scenario.snapshots[0],original);
        assert.ok(scenario.snapshots.slice(1).includes(updated));
        assert.equal(sql(`select count(*) from memory_revision where statement='${scenario.stale}'`),'0');
        assert.equal(sql(`select statement from memory_supported_revision where item_id='${initial.itemId}' and
            state='PUBLISHED' and current_revision=revision`),updated);
        assert.ok(Number(sql(`select attempt from memory_job where kind='ANALYZE' AND turn_id='${old.id}'`))>=2);
    }
    await post('session',{username:'replay-b',password:passwordB});
    const main=await post('conversations/main');
    assert.equal(sql(`select entry from conversation where id='${main.id}'`),'MAIN');
    // Use yesterday's trusted submission/turn dates only for the first turn of this isolated schema.
    sql("ALTER TABLE conversation_message ALTER submitted_at SET DEFAULT (now()-interval '1 day'); ALTER TABLE conversation_turn ALTER created_at SET DEFAULT (now()-interval '1 day')");
    let firstDay;
    try {
        firstDay=await turn(dailyPreferences[0],main.id);
        await until(()=>status(firstDay.id)==='1','first daily preference published');
    } finally {
        sql("ALTER TABLE conversation_message ALTER submitted_at SET DEFAULT now(); ALTER TABLE conversation_turn ALTER created_at SET DEFAULT now()");
    }
    const secondDay=await turn(dailyPreferences[1],main.id);
    await until(()=>status(secondDay.id)==='1','second daily preference published');
    const coverageOf=id=>JSON.parse(sql(`select coalesce(json_agg(json_build_object('item',r.item_id,'revision',r.revision,
        'source',m.id,'date',(m.submitted_at at time zone 'Asia/Singapore')::date,'statement',r.statement,
        'chat',m.conversation_id,'turn',m.turn_id,'state',r.state) order by r.created_at),'[]') from conversation_message m
        join memory_evidence e on e.source_id=m.id join memory_revision r using(item_id,revision) where m.turn_id='${id}'`));
    const daily=[firstDay,secondDay].map(t=>coverageOf(t.id));
    assert(daily.every(rows=>rows.length===1));
    assert.equal(sql(`select date '${daily[1][0].date}'-date '${daily[0][0].date}'`),'1');
    for (const [i,[row]] of daily.entries()) {
        assert.equal(row.chat,main.id);
        assert.equal(row.state,'PUBLISHED');
        assert.equal(row.statement,dailyPreferences[i]);
        assert(reviews.some(snapshot=>snapshot.sources.some(s=>s.quote===row.statement
            && s.occurredAt.slice(0,10)===row.date)));
        const ask='取回我的第'+(i+1)+'条工艺偏好。';
        fixtureCalls.set(ask,{name:'memory_get',args:{itemId:row.item}});
        const read=await turn(ask);
        await until(()=>sql(`select state from conversation_turn where id='${read.id}'`)==='COMPLETED','cross-day read');
        assert(sql(`select receipt from conversation_tool_call where turn_id='${read.id}' and tool='memory_get' and state='SUCCEEDED'`).includes(row.statement));
    }
    console.log('PASS two dated turns in the same MAIN reviewed, published and retrieved independently',main.id,daily.map(([r])=>r.date));
    const jobs=[];
    for (const fact of retryPreferences) jobs.push(await turn(fact));
    const ids=jobs.map(job=>"'"+job.id+"'").join(',');
    await until(()=>sql(`select count(*) from memory_job where kind='ANALYZE' AND turn_id in (${ids}) and completed_at is null`)==='3','three independent jobs queued');
    releaseCoverage();
    const bad=jobs[1].id;
    await until(()=>sql(`select count(*) from memory_job where kind='ANALYZE' AND turn_id='${bad}' and last_failure is not null
        and attempt=1 and completed_at is null and claim_id is null`)==='1','model failure recorded for the middle job');
    sql(`update memory_job set available_at='infinity' where kind='ANALYZE' AND turn_id='${bad}' and completed_at is null`);
    await until(()=>status(jobs[0].id)==='1' && status(jobs[2].id)==='1','unaffected jobs published');
    assert.deepEqual(coverageOf(bad),[]);
    const peers=[jobs[0],jobs[2]].map(j=>coverageOf(j.id));
    assert(peers.every((rows,i)=>rows.length===1 && rows[0].revision===1 && rows[0].state==='PUBLISHED'
        && rows[0].statement===retryPreferences[2*i]));
    sql(`update memory_job set available_at=now() where kind='ANALYZE' AND turn_id='${bad}' and completed_at is null`);
    await until(()=>status(bad)==='1','only the failed review retried and published');
    assert.deepEqual([jobs[0],jobs[2]].map(j=>coverageOf(j.id)),peers);
    assert.equal(sql(`select first_failure is not null and last_failure is null from memory_job
        where turn_id='${bad}' and kind='ANALYZE'`),'t');
    const retried=coverageOf(bad);
    assert(retried.length===1 && retried[0].state==='PUBLISHED' && retried[0].revision===1 && retried[0].statement===retryPreferences[1]);
    for (const [i,j] of jobs.entries()) {
        assert.equal(sql(`select attempt from memory_job where kind='ANALYZE' AND turn_id='${j.id}'`),i===1?'2':'1');
        assert.equal(reviews.filter(snapshot=>snapshot.sources.some(s=>s.quote===retryPreferences[i])).length,i===1?2:1);
    }
    console.log('PASS three queued reviews, isolated provider failure and retry; other two revisions unchanged',jobs.map(j=>j.id));
    console.log('Controlled replay passed: natural write, zero proposals, stale publish rejection, crash recovery, durable large-source pagination, bounded collaboration context, multi-party role attribution, actor-scoped handoff, cross-user isolation, contested report, duplicate source, cross-app lookup, identity correction, feed revocation, grant expiry, clean group history, selection-driven audience draft, version-only vs continuing group grants, and stale save/revise after an owner correction.');
    }
} finally {
    releaseCoverage();
    releaseRepair();
    release();
    releaseInterrupted();
    releaseLong();
    for (const review of latePrivateReviews.values()) review.release();
    if (processHandle && processHandle.exitCode === null && processHandle.signalCode === null) {
        const stopped = once(processHandle, 'exit');
        processHandle.kill('SIGTERM');
        await stopped;
    }
    model.closeAllConnections();
    model.close();
    log.end();
    if (ownsSchema) sql('DROP SCHEMA ' + schema + ' CASCADE');
    await unlink(jar);
}
