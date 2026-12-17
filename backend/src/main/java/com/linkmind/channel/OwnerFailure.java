package com.linkmind.channel;

import com.linkmind.channel.ChannelMapper.ToolStatus;
import com.linkmind.model.ModelFault;
import java.util.List;

/** An owner can receive this without another model call. No upstream messages or private tool data. */
public final class OwnerFailure {
    private OwnerFailure() {}

    public static String describe(String reason, List<ToolStatus> tools) {
        String cause = switch (reason) {
            case "STREAM_TIMEOUT" -> "等待回复超时";
            case "TURN_TIMEOUT" -> "本轮处理时间已用完，没能完成答复";
            case "MODEL_RATE_LIMIT" -> "模型服务暂时限流";
            case "MODEL_QUOTA","TURN_COST_LIMIT","TURN_USAGE_UNKNOWN" -> "当前额度或费用限制使任务暂停";
            case "MODEL_AUTH","MODEL_KEY_MISSING" -> "模型凭据不可用，请检查设置";
            case "MODEL_REQUEST_REJECTED","MODEL_HTTP_ERROR","INVALID_STREAM","MODEL_INCOMPLETE" -> "模型服务没能处理这次请求";
            case "WORKER_INTERRUPTED" -> "执行进程中断";
            case "OUTPUT_TRUNCATED","CONTEXT_FULL" -> "本轮达到模型长度上限";
            default -> ModelFault.recoverable(reason) ? "模型服务暂时没有完成回复" : null;
        };
        if (cause==null) return null;
        boolean unknown = tools.stream().anyMatch(t -> "UNKNOWN".equals(t.state()) || "DISPATCHED".equals(t.state())
                || "UNKNOWN".equals(t.status()));
        if (unknown) return cause+"。有操作结果待核对，请先在活动记录中查看，避免重复提交。";
        String next = ModelFault.recoverable(reason) || "WORKER_INTERRUPTED".equals(reason)
                ? "可以稍后让我继续。" : "请在活动记录中查看详情。";
        return cause+"。"+next;
    }
}
