package com.tianaiagent.domain.medical.service.routing.filter;

import com.tianaiagent.domain.medical.model.valobj.IntentRoutingPolicyVO;

import java.util.Locale;
import java.util.List;
import java.util.regex.Pattern;
import static com.tianaiagent.domain.medical.model.valobj.IntentRoutingPolicyVO.*;

import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory.DynamicContext;
import org.springframework.stereotype.Component;

@Component
public class ToolInventoryFilter implements IIntentRoutingFilter {
    private static final Pattern TOOL_INVENTORY_REQUEST = Pattern.compile(
            "(?:请问|请)?(?:你|系统)?(?:现在|当前|目前)?"
                    + "(?:(?:有哪些|有什么|能用哪些|可以使用哪些|支持哪些)(?:可用的)?"
                    + "|(?:列出|查看|显示)(?:当前|所有)?(?:可用的?)?)"
                    + "(mcp)?工具(?:列表|清单|可用|可以用|可以使用)?");
    @Override
    public IntentRoutingDecisionVO apply(IntentRoutingCommandEntity request, DynamicContext context) {
        String message = request.message();
        var inventory = TOOL_INVENTORY_REQUEST.matcher(
                message.toLowerCase(Locale.ROOT).replaceAll("\\s+|[?？。！!]+$", ""));
        if (inventory.matches()) {
            String intent = inventory.group(1) == null ? TOOL_INVENTORY : MCP_TOOL_INVENTORY;
            return new IntentRoutingDecisionVO(message.trim(), List.of(intent), 1.0, "KEYWORD", false, context.getRiskLevel());
        }

        return null;
    }
}
