package com.linkmind.channel;

import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.model.ModelFault;
import java.util.List;

/** An owner can receive this without another model call. No upstream messages or private tool data. */
public final class OwnerFailure {
    private OwnerFailure() {}

    public static String describe(String reason, List<ToolRow> tools) {
        String cause = switch (reason) {
            case "STREAM_TIMEOUT","TURN_TIMEOUT" -> "等待回复超时";
            case "MODEL_RATE_LIMIT" -> "模型服务暂时限流";
            case "MODEL_QUOTA","TURN_COST_LIMIT","TURN_USAGE_UNKNOWN" -> "当前额度或费用限制使任务暂停";
            case "MODEL_AUTH","MODEL_KEY_MISSING" -> "模型凭据不可用，请检查设置";
            case "MODEL_REQUEST_REJECTED","MODEL_HTTP_ERROR","INVALID_STREAM","MODEL_INCOMPLETE" -> "模型服务没能处理这次请求";
            case "WORKER_INTERRUPTED" -> "执行进程中断";
            case "OUTPUT_TRUNCATED","CONTEXT_FULL" -> "本轮达到模型长度上限";
            default -> ModelFault.recoverable(reason) ? "模型服务暂时没有完成回复" : null;
        };
        if (cause==null) return null;
        boolean unknown = tools.stream().anyMatch(t -> "UNKNOWN".equals(t.state()) || "DISPATCHED".equals(t.state()));
        long count = tools.stream().filter(t -> "SUCCEEDED".equals(t.state())).count();
        String progress = unknown ? "有操作结果待核对，请先别重复提交。" : count>0
                ? "已保留 " + count + " 条工具回执，任务尚未完成。" : "本次任务尚未完成。";
        String next = ModelFault.recoverable(reason) || "WORKER_INTERRUPTED".equals(reason)
                ? "可以稍后让我继续。" : "请在活动记录中查看详情。";
        return cause+"。"+progress+next;
    }
}
