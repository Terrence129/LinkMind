import assert from 'node:assert/strict';

// Exercise a real MAIN through the same history and deep-link paths as a CHAT.
// A new, empty MAIN is intentionally absent from the sidebar.
export async function openMain(page) {
    await page.locator('#chat-title').waitFor();
    const {origin} = new URL(page.url());
    const response = await page.request.post(origin + '/api/conversations/main', {headers: {origin}});
    assert.equal(response.status(), 200);
    const main = await response.json();
    assert.equal(main.entry, 'MAIN');
    const row = page.locator(`[data-conversation-id="${main.id}"]`);
    if (await row.isVisible()) await row.click();
    else await page.goto(origin + '/?chat=' + main.id);
    await page.waitForURL(url => url.searchParams.get('chat') === main.id && !url.searchParams.has('activity'));
    await page.locator('#message').waitFor();
    const view = await page.request.get(origin + '/api/conversations/' + main.id + '/messages');
    assert.equal(view.status(), 200);
    const {conversation} = await view.json();
    assert.equal(conversation.id, main.id);
    assert.equal(conversation.entry, 'MAIN');
    return main.id;
}
