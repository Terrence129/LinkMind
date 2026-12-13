import assert from 'node:assert/strict';

export const modelControl = page => page.getByRole('button', {name: '模型与思考强度', exact: true});

export async function openModelControl(page) {
    await modelControl(page).click();
    return page.getByRole('dialog', {name: '选择模型与思考强度', exact: true});
}

export async function selectChatModel(page, provider, model) {
    const popup = await openModelControl(page);
    await popup.getByRole('option', {name: `${provider} · ${model}`, exact: true}).click();
}

export async function selectChatEffort(page, effort) {
    const popup = await openModelControl(page);
    await popup.locator(`[data-effort="${effort}"]`).click();
}

export async function conversationActions(page) {
    await page.getByRole('button', {name: '当前对话操作'}).click();
    return page.getByRole('menu', {name: '当前对话操作'});
}

export async function sendChat(page, text, delivery) {
    const editor = page.getByLabel('消息', {exact: true});
    await editor.fill(text);
    if (delivery) await page.getByRole('button', {name: '更多发送方式'}).waitFor();
    const sent = page.waitForResponse(r => r.url().endsWith('/turns') && r.request().method() === 'POST');
    if (delivery) await editor.press(delivery === 'QUEUE' ? 'ControlOrMeta+Enter' : 'Enter');
    else await page.getByRole('button', {name: '发送', exact: true}).click();
    const response = await sent;
    if (delivery) assert.equal(response.request().postDataJSON().delivery, delivery);
    return response;
}
