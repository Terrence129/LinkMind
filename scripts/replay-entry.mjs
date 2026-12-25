import assert from 'node:assert/strict';

// Empty MAINs also open through the pinned shortcut. Verify ownership via the session response.
export async function openMain(page) {
    await page.locator('#chat-title').waitFor();
    const {origin} = new URL(page.url());
    const link = page.locator('.sidebar-primary .assistant-link');
    const menu = page.getByRole('button', {name: /^(会话列表|显示侧栏)$/});
    if (await menu.isVisible()) await menu.click();
    await link.click();
    await page.locator('.assistant-link[aria-current="page"][data-conversation-id]').waitFor({state:'attached'});
    const id = await link.getAttribute('data-conversation-id');
    assert.equal(new URL(page.url()).searchParams.get('chat'), id);
    assert.equal(await page.locator('.session-list [data-conversation-id="' + id + '"]').count(), 0);
    await page.locator('#message').waitFor();
    const view = await page.request.get(origin + '/api/conversations/' + id + '/messages');
    assert.equal(view.status(), 200);
    const {conversation} = await view.json();
    assert.equal(conversation.id, id);
    assert.equal(conversation.entry, 'MAIN');
    return id;
}
