// Use the reader's local clock for the same instant in activity, chat and result views.
const full = new Intl.DateTimeFormat('zh-CN', {dateStyle: 'medium', timeStyle: 'short'});

export function formatDateTime(iso: string) {
    return full.format(new Date(iso));
}
