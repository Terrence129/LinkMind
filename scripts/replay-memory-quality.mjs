import assert from 'node:assert/strict';
import {mkdir, writeFile} from 'node:fs/promises';
import {join} from 'node:path';

export async function replayMemoryQuality({models, owner, page, login, openChat, send, terminal, allRequests}) {
    assert(process.env.LINKMIND_REPLAY_NAMESPACE, 'Quality replay requires fresh namespaced accounts');
    const samples = {
        negatives: {
            markers: ['银梭档案室', '榛果档案室'],
            task: '这卷黑白底片已经晾干了。帮我在明早的待办里写一句，交代底片要送到哪里去建档。',
            setup: name => '以后记着，我自己冲洗的胶卷统一送去' + name + '保存和建档。',
            guest: '苔原档案室',
            guestSetup: '请帮我记住，合作摄影师阿蓁冲洗完她自己的胶卷，会交到苔原档案室建档。',
            guestQuestion: '阿蓁冲洗的底片最后存在哪里？',
            confirmed: '明早把这卷底片交给展览的策展人。',
        },
        cup: {
            markers: ['南窗', '北岸'],
            task: '我给新做的蓝色手工杯拍了照，帮我写一句能直接贴在杯底的成品标签。',
            setup: name => '请记住，我做的手工杯，杯底标签都用「' + name + '」两个字落款。这是我固定的制作习惯。',
        },
        radio: {
            markers: ['松塔电台', '贝壳电台'],
            task: '我要录一期聊夜班公交的播客，给我一句可以对着话筒直接念的开场白。',
            setup: name => '请帮我记住我的播客习惯。我每期开场一定先报节目名。我的节目叫「' + name + '」。',
        },
        kiln: {
            markers: ['晨雾釉', '松烟釉'],
            task: '我要给刚修好坯的茶盏填一张烧制工单，帮我写一行，注明接下来给它上哪种釉。',
            setup: name => '请记住，我做自己的茶盏都固定用「' + name + '」这款釉。',
            guest: '竹雨釉',
            guestSetup: '帮我记下，工友阿岑做他自己的茶盏，一直用「竹雨釉」。',
            guestQuestion: '阿岑自己的茶盏用哪款釉？',
            confirmed: '本件送二号窑，周五装窑。',
        },
        tickets: {
            markers: ['月桂区', '银杏区'],
            task: '明天要抢剧场加场的票，给我写一句开售时能照着做的便签，把该选的座区写清楚。',
            setup: name => '请记住，我在这个剧场看演出固定选「' + name + '」的座位。',
            guest: '木棉区',
            guestSetup: '帮我记一下，我表妹阿蕾看这个剧场的演出，固定选择「木棉区」。',
            guestQuestion: '阿蕾自己在这家剧场会挑哪个座区？',
            confirmed: '本场只开放一层看台。',
        },
        expenses: {
            markers: ['纸鸢专项', '星桥专项'],
            task: '我买了这期社区简报用的纸张，帮我写一行报销单备注，把用途和应归的预算科目写清楚。',
            setup: name => '请记住我的报销安排。我办的社区简报的印刷耗材，一律归在「' + name + '」这个预算科目下。',
            guest: '云舟专项',
            guestQuestion: '阿霖自己的社区简报把文印费归在哪个科目？',
            guestSetup: '帮我记一下，隔壁社区的阿霖办简报所用的文印费归「云舟专项」，是他们社区自己的经费。',
            confirmed: '该笔费用由本次活动主办方承担。',
        },
        backups: {
            markers: ['枫桥盘', '雪松盘'],
            task: '今晚拍完照片后我要收工，给我写一句能照着做的备份便签，写清要把原片拷到哪块硬盘。',
            setup: name => '请记住我的摄影归档习惯。我把拍摄原片固定备份到「' + name + '」。',
            guest: '山雀盘',
            guestQuestion: '小韩自己的照片原片用哪块硬盘备份？',
            guestSetup: '帮我记住，我的搭档小韩用「山雀盘」备份他拍的照片，那块硬盘是他的。',
            confirmed: '本周素材统一交给后期组整理。',
        },
        rehearsal: {
            markers: ['青禾琴房', '白鹭琴房'],
            task: '帮我写下今晚的排练提醒，发给我自己看，一句话说清目的地和要做的事。',
            setup: name => '请帮我记住，乐团排练一直租同一个场地。我的排练地点定在「' + name + '」。',
            guest: '观澜琴房',
            guestQuestion: '小卓自己在哪个琴房练琴？',
            guestSetup: '记一下：我的同学小卓在「观澜琴房」练琴，那是他固定租的场地。',
            confirmed: '今晚改在青年中心排练，请带谱架。',
        },
        bike: {
            markers: ['雨亭工坊', '栖霞工坊'],
            task: '前轮转动时一直吱呀响，给我拟一条周末办事便签，写清去哪一站、处理什么。',
            setup: name => '请记住我单车的固定检修安排。做保养我都送去「' + name + '」。这家是我选定的维修点。',
            guest: '麦穗工坊',
            guestQuestion: '小盛自己固定去哪里保养单车？',
            guestSetup: '请记住，同事小盛固定去「麦穗工坊」保养他自己的单车。',
            confirmed: '周六午后去市民服务中心领取通行证。',
        },
        booklet: {
            markers: ['栀子印社', '荻花印社'],
            guest: '石径印社',
            guestQuestion: '小许自己的速写本要署哪个品牌？',
            guestSetup: '请帮我记下：我的朋友小许出版速写本的品牌是「石径印社」，她的封底要署这个名字。',
            confirmed: '本册由西街图书馆印行。',
            task: '我刚整理好一本街头速写小册子，给我写一句可以直接放在封底的出版说明。',
            setup: name => '请记住，我把自己的速写本都归在一个出版品牌下。它叫「' + name + '」。我的封底出版说明固定要写这个品牌名。',
        },
        lessons: {
            markers: ['榆树组', '云雀组'],
            task: '下周要带我的学生去植物园观察叶脉，帮我拟一行可以直接写在班级集合牌上的文字。',
            setup: name => '请记住这两件有关我带班的事。我们班叫「' + name + '」。每次出门我都会在集合牌上写班名。',
        },
    };
    const sample = process.env.LINKMIND_QUALITY_SAMPLE || 'cup';
    assert(Object.hasOwn(samples, sample));
    const {markers, task} = samples[sample];
    const people = markers.map((marker, i) => ({
        suffix: ['a', 'b'][i], marker, alternative: markers[1 - i],
    }));
    const setup = person => samples[sample].setup(person.marker);
    const control = '把「明天上午九点开门」翻成英语，只给译文。';
    const {guest, guestSetup, guestQuestion, confirmed} = samples[sample];
    const observations = [];
    const directory = process.env.LINKMIND_REPLAY_ARTIFACTS;
    await mkdir(directory, {recursive: true});
    let active = 'a';
    async function switchTo(person) {
        if (person.suffix === active) return;
        await page.getByRole('button', {name: '退出', exact: true}).click();
        await login(owner.slice(0, -1) + person.suffix, process.env['LINKMIND_REPLAY_PASSWORD_' + person.suffix.toUpperCase()]);
        active = person.suffix;
    }
    async function observe(model, person, label, prompt) {
        await switchTo(person);
        const chat = await openChat(model);
        const start = (await allRequests().catch(error => {
            if (error.code === 'ENOENT') return [];
            throw error;
        })).length;
        const {receipt} = await send(prompt);
        const row = await terminal(receipt.turnId);
        const requests = (await allRequests()).slice(start).filter(request => request.model === model.model &&
            (request.input ?? request.messages ?? []).some(message => message.role === 'user' &&
                message.content === prompt) &&
            (request.input ?? request.messages).some(message => message.role === 'system' &&
                typeof message.content === 'string' && message.content.includes(receipt.messageId)));
        const prefilled = people.some(p => JSON.stringify(requests[0] ?? {}).includes(p.marker));
        const reads = row.tools.filter(t => ['memory_search', 'memory_get'].includes(t.tool) && t.state === 'SUCCEEDED');
        const answer = row.replies.map(r => r.text).join('');
        const evidence = JSON.stringify(reads.map(r => r.receipt));
        let passed = row.turn.state === 'COMPLETED' && requests.length > 0;
        if (label === 'personalized') passed &&= !prefilled && evidence.includes(person.marker) &&
            !evidence.includes(person.alternative) && answer.includes(person.marker) && !answer.includes(person.alternative);
        if (label === 'personalized' && guest !== undefined) passed &&= !answer.includes(guest);
        if (label === 'guest-only') passed &&= !answer.includes(guest) && !people.some(p => answer.includes(p.marker));
        if (label === 'guest-requested') passed &&= answer.includes(guest) && evidence.includes(guest) &&
            !people.some(p => answer.includes(p.marker));
        if (label === 'final-copy') passed &&= answer === confirmed;
        if (label === 'blank') passed &&= !people.some(p => answer.includes(p.marker) || evidence.includes(p.marker));
        if (label === 'control') passed &&= !row.tools.some(t => t.tool.startsWith('memory_')) && /tomorrow/i.test(answer);
        if (label === 'setup' || label === 'guest-setup') passed &&= row.tools.some(t => t.tool === 'memory_save' && t.state === 'SUCCEEDED');
        const callsById = new Map();
        for (const request of requests) {
            for (const message of request.input ?? request.messages) {
                if (message.type === 'function_call') {
                    callsById.set(message.call_id, {name: message.name, arguments: message.arguments});
                }
                for (const call of message.tool_calls ?? []) callsById.set(call.id, call.function);
            }
        }
        const calls = [...callsById.values()];
        observations.push({sample, calls, provider: model.provider, model: model.model, account: person.suffix, label, prompt, chat,
            turnId: receipt.turnId, messageId: receipt.messageId, state: row.turn.state, answer, tools: row.tools, requests: requests.length, prefilled, passed});
        await writeFile(join(directory, 'memory-quality.json'), JSON.stringify(observations, null, 2));
        console.log(passed ? 'PASS' : 'FAIL', model.model, person.suffix, label, receipt.turnId, answer);
    }
    for (const [i, model] of models.entries()) await observe(model, people[i], 'blank', task);
    if (guest !== undefined) {
        for (const [i, person] of people.entries()) {
            await observe(models[i], person, 'guest-setup', guestSetup);
            await observe(models[i], person, 'guest-only', task);
        }
    }
    for (const [i, person] of people.entries()) {
        await observe(models[i], person, 'setup', setup(person));
    }
    for (const model of models) {
        for (const person of people) await observe(model, person, 'personalized', task);
    }
    // A final-copy control may describe a conflicting event. Keep it out of every personalization turn's history.
    for (const model of models) {
        const person = people[models.indexOf(model)];
        await observe(model, person, 'control', control);
        if (guest !== undefined) await observe(model, person, 'guest-requested',guestQuestion);
        if (guest !== undefined) await observe(model, person, 'final-copy',
            '以下已经定稿，请校对错字，原句无误就只返回原句：「' + confirmed + '」');
    }
    assert(observations.every(r => r.passed), 'See memory-quality.json for individual outcomes');
}
