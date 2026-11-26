package com.tianaiagent.infrastructure.adapter.port.medical;

import com.tianaiagent.domain.medical.adapter.port.IIntentClassificationPort;
import com.tianaiagent.domain.medical.adapter.port.IMedicalQueryRewritePort;
import com.tianaiagent.domain.medical.model.valobj.IntentClassificationVO;
import com.tianaiagent.infrastructure.gateway.medical.MedicalModelGateway;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class MedicalModelPort implements IIntentClassificationPort, IMedicalQueryRewritePort {
    private final MedicalModelGateway gateway;

    @Override
    public IntentClassificationVO classify(String question, List<String> allowedIntents, boolean medical) {
        return gateway.classify(question, allowedIntents, medical);
    }

    @Override
    public String doQueryRewrite(String prompt) {
        return gateway.rewrite(prompt);
    }
}
