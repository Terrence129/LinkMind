export type ComposerPreferences = {
    followUp: 'STEER' | 'QUEUE';
    enter: 'enter' | 'multiline' | 'always';
};

export const followUpLabels = {STEER: '当轮改向', QUEUE: '排队发送'};
export const modifiedEnter = /Mac|iPhone|iPad/.test(navigator.platform) ? '⌘ Enter' : 'Ctrl+Enter';

export function alternateShortcut(enter: ComposerPreferences['enter']) {
    return enter === 'enter' ? modifiedEnter : modifiedEnter.replace('Enter', 'Shift+Enter');
}
