package com.example.langchain4j.graph;

import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.graph.task.model.TaskOperation;
import com.example.langchain4j.graph.task.nodes.TaskConfirmNode;
import com.example.langchain4j.tool.confirmation.ConfirmationService;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 写确认安全门禁：在生成确认令牌前校验请求是否属于当前已上线的写领域。
 *
 * 该包装器优先于基础 TaskConfirmNode 注入图。模型把“清空额度、取消订单”等
 * 未支持动作误映射到演示写工具时，这里 fail-closed，不能生成可确认动作。
 */
@Primary
@Component
public class GuardedTaskConfirmNode extends TaskConfirmNode {

    /** 复用原确认节点的令牌创建和状态输出，包装器只增加确定性领域门禁。 */
    public GuardedTaskConfirmNode(ConfirmationService confirmationService) {
        super(confirmationService);
    }

    /**
     * 能力：仅在写操作属于“完成/关闭任务或记录”时放行确认令牌创建。
     *
     * @param state 当前图状态
     * @return 原确认节点增量，或清空待确认动作后的安全错误
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        if (TaskOperation.parse(state.taskOperation()) == TaskOperation.WRITE
                && !isSupportedWriteIntent(state.effectiveQuery())) {
            return error("当前仅支持将任务或记录标记为完成/关闭，无法执行其他修改");
        }
        return super.apply(state);
    }

    /**
     * 能力：判断请求是否同时包含已支持的写动作和目标对象。
     *
     * 当前系统只有 complete_demo_record，因此需要动作与任务/记录/演示对象同时出现。
     */
    private boolean isSupportedWriteIntent(String query) {
        String text = query == null ? "" : query;
        boolean supportedAction = text.contains("完成") || text.contains("关闭");
        boolean supportedTarget = text.contains("任务")
                || text.contains("记录")
                || text.contains("演示");
        return supportedAction && supportedTarget;
    }

    /** 构造安全拒绝增量，同时清空确认卡片，避免前端展示错误动作。 */
    private Map<String, Object> error(String message) {
        return Map.of(
                WorkflowState.ERROR, message,
                WorkflowState.TASK_PENDING_ACTION, Map.of(),
                WorkflowState.TASK_CONFIRMATION_REQUIRED, false);
    }
}
