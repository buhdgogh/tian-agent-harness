package com.tianaiagent.domain.medical.service.routing.filter;

import cn.bugstack.wrench.design.framework.link.model2.handler.ILogicHandler;

import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory.DynamicContext;

/** 返回 null 表示继续责任链，返回识别结果表示短路结束。 */
public interface IIntentRoutingFilter extends ILogicHandler<IntentRoutingCommandEntity, DynamicContext, IntentRoutingDecisionVO> {}
