package com.tianaiagent.domain.medical.adapter.port;

import com.tianaiagent.domain.medical.model.valobj.IntentClassificationVO;
import java.util.List;

/** 领域只声明分类能力，具体模型调用由基础设施适配器完成。 */
public interface IIntentClassificationPort {
    IntentClassificationVO classify(String question, List<String> allowedIntents, boolean medical);
}
