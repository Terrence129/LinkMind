export type App = {id: string; name: string; description: string; provider: string; endpoint: string};
export type Bundle = {keyUrl?: string; id: string; name: string; services: {id: string; name: string; endpoint: string; description: string}[]};
export type Catalog = {apps: App[]; warning?: string};
type Tool = {name: string; description: string; readOnly: boolean; destructive?: boolean; inputSchema: object};
export type Auth = 'API_KEY' | 'NONE' | 'TOKEN' | 'OAUTH';
export type Connection = {
    credentialId?: string; serviceId?: string; appScope?: string;
    id: string; name: string; account: string; endpoint: string; auth: Auth; kind: 'MCP' | 'OPENAPI';
    status: 'DRAFT' | 'READY' | 'PAUSED' | 'REVIEW' | 'INVALID'; version: number;
    tools: Tool[]; allowed: string[]; automatic: string[]; error?: string;
};
export type Change = {connection: Connection; authorizationUrl?: string};
export type Confirmation = {id: string; question: string; message: string};
export type Request = {
    confirmation?: Confirmation;
    id: string; conversationId: string; kind: 'CALL' | 'CONNECT' | 'WATCH'; name: string; reason: string;
    appId?: string; endpoint?: string; spec?: string; compatibleIds?: string[]; connectionId?: string; tool?: string;
    arguments?: object; createdAt: string; intervalSeconds?: number; pageField?: string; gmailHistoryAvailable?: boolean;
};
type Watch = {
    id: string; connectionId: string; tool: string; intervalSeconds: number; status: string; detail?: string;
    followPages?: boolean; checkedAt?: string; gapStart?: string; gapEnd?: string;
};
export type Snapshot = {
    bundles?: Bundle[];
    approval?: {revision?: string; modes: Record<string,string>};
    presetAuth?: Record<string, 'NONE' | 'OAUTH'>;
    missingOAuthClients?: string[];
    delivery?: {email: string; revision: string | null};
    connections: Connection[]; requests: Request[]; watches: Watch[];
    history: {id: string; connectionId: string | null; tool: string; status: string; createdAt: string; detail?: string}[];
};
export const requestTitle = {CONNECT: '连接应用', CALL: '执行一次', WATCH: '持续关注'};
export const status = {READY: '已启用', DRAFT: '待认证', REVIEW: '待核对权限', PAUSED: '已暂停', INVALID: '需要检查'};
export const logStatus: Record<string, string> = {
    AUTOMATIC: '读取中', PENDING: '待确认', DISPATCHED: '已派发，等候结果', RETURNED: '服务已返回', UNKNOWN: '结果待核对', CHECKED: '本人已核对', FAILED: '未完成',
    CANCELLED: '已取消', EXPIRED: '已失效', ACTIVE: '关注中', STOPPED: '已停止', RESUMED: '已恢复', RETRYING: '正在重试',
};
export function frequency(seconds: number) {
    return seconds % 60 ? `每 ${seconds} 秒` : `每 ${seconds / 60} 分钟`;
}
export function dateTime(value: string) {
    return new Date(value).toLocaleString('zh-CN', {month:'short', day:'numeric', hour:'2-digit', minute:'2-digit'});
}

// Adapted from Hermes Agent, derive-tools.ts at de69cdd (MIT, see ../../CONNECTOR_NOTICES.md).
// Presentation only. Availability and dispatch permissions always come from the server.
type ToolFilter = {query: string; facet: 'all' | 'read' | 'review' | 'allowed'};
function toolMatchesQuery(tool: Tool, query: string): boolean {
    const needle = query.trim().toLowerCase();
    return needle.length === 0 || tool.name.toLowerCase().includes(needle) ||
        (tool.description ?? '').toLowerCase().includes(needle);
}

export function filterTools(tools: readonly Tool[], filter: ToolFilter, enabled: Set<string>) {
    return tools.filter(tool =>
        toolMatchesQuery(tool, filter.query) &&
        (filter.facet === 'all' || (filter.facet === 'allowed' ? enabled.has(tool.name) :
            (filter.facet === 'read') === tool.readOnly))
    );
}
